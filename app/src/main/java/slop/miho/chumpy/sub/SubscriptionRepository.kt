package slop.miho.chumpy.sub

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import slop.miho.chumpy.db.ChumpyDatabase
import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.ProfileType
import slop.miho.chumpy.db.SubscriptionEntity
import slop.miho.chumpy.db.SubscriptionRequestSettings
import slop.miho.chumpy.db.balancerMemberKeys
import slop.miho.chumpy.db.computeLinkKey
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Owns subscriptions and their profiles: adding, refreshing, deleting and the manual
 * import path. A refresh replaces the subscription's profile rows wholesale, but profiles
 * whose [slop.miho.chumpy.db.ProfileEntity.linkKey] survives carry their identity — and
 * with it the selection state and the last measured ping — over to the new rows.
 *
 * Each subscription with auto-update on gets one unique periodic WorkManager job, its
 * interval taken from the panel's `profile-update-interval` header when present.
 */
class SubscriptionRepository(
    context: Context,
    private val db: ChumpyDatabase,
    private val tunnelUp: () -> Boolean,
    private val happSpoof: () -> HappSpoof.Fingerprint?,
) {
    private val context: Application = context.applicationContext as Application

    private companion object {
        const val TAG = "Chumpy/SubRepo"
        const val DEFAULT_UPDATE_HOURS = 24L
        const val MIN_UPDATE_HOURS = 1L
        const val MAX_UPDATE_HOURS = 24L * 14
        const val WORK_PREFIX = "subscription-update-"
    }

    private val refreshLocks = ConcurrentHashMap<String, Mutex>()

    private val fetcher = SubscriptionFetcher(tunnelUp, happSpoof) {
        with(HappSpoof) {
            slop.miho.chumpy.data.SettingsStore.settings(this@SubscriptionRepository.context).value
                .copy(spoofMode = slop.miho.chumpy.data.SpoofMode.HAPP).happFingerprint()
        }
    }
    private val subscriptions = db.subscriptionDao()
    private val profiles = db.profileDao()

    fun subscriptions(): Flow<List<SubscriptionEntity>> = subscriptions.all()

    /** The manual (subscription-less) profile count, as a flow — the setup gate watches it. */
    val manualProfileCount: Flow<Int> = profiles.manualCount()

    fun profilesOf(subscriptionId: String?): Flow<List<ProfileEntity>> =
        profiles.bySubscription(subscriptionId)

    suspend fun subscriptionById(id: String): SubscriptionEntity? = subscriptions.byId(id)

    suspend fun profileById(id: String): ProfileEntity? = profiles.byId(id)

    suspend fun profileCount(): Int = profiles.count()

    /** Fetches, parses and stores a new subscription; the URL is the identity. */
    suspend fun addSubscription(url: String, name: String? = null): Result<SubscriptionEntity> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (body, metadata) = fetchWithNestedExpansion(url, SubscriptionRequestSettings())
                val headerSources = GeodataSources.parseSafely(metadata.geodataSources)
                val parsed = SubscriptionParser.parse(body).map {
                    it.copy(geodataSources = GeodataSources.merge(headerSources, it.geodataSources))
                }
                require(parsed.isNotEmpty()) { "No server links found in the response" }

                val id = UUID.randomUUID().toString()
                val entity = SubscriptionEntity(
                    id = id,
                    name = name?.takeIf { it.isNotBlank() }
                        ?: metadata.title
                        ?: fetcher.hostNameOf(url),
                    url = url.trim(),
                    lastUpdateAttempt = System.currentTimeMillis(),
                    lastUpdateSuccess = System.currentTimeMillis(),
                    updateIntervalHours = metadata.updateIntervalHours,
                    uploadBytes = metadata.uploadBytes,
                    downloadBytes = metadata.downloadBytes,
                    totalBytes = metadata.totalBytes,
                    expireEpochSeconds = metadata.expireEpochSeconds,
                    logoPath = refreshLogo(id, metadata.logoUrl, previousPath = null),
                    supportUrl = metadata.supportUrl,
                    webPageUrl = metadata.webPageUrl,
                    announcement = metadata.announcement,
                )
                db.withTransaction {
                    subscriptions.upsert(entity)
                    profiles.replaceProfiles(entity.id, stamped(parsed, entity.id, oldProfiles = emptyList()))
                }
                scheduleAutoUpdate(entity, justFetched = true)
                Log.i(TAG, "Added subscription ${entity.id} with ${parsed.size} profiles")
                entity
            }.onFailure { logFailure("add", null, it) }
        }

    /** Re-fetches a subscription and swaps its profiles in place. */
    suspend fun updateSubscription(id: String): Result<SubscriptionEntity> =
        withContext(Dispatchers.IO) {
            refreshLocks.getOrPut(id) { Mutex() }.withLock {
                runCatching {
                    val entity = subscriptions.byId(id) ?: error("Subscription not found")
                    val attemptAt = System.currentTimeMillis()
                    try {
                        val (body, metadata) = fetchWithNestedExpansion(entity.url, entity.requestSettings)
                        val headerSources = GeodataSources.parseSafely(metadata.geodataSources)
                        val parsed = SubscriptionParser.parse(body).map {
                            it.copy(geodataSources = GeodataSources.merge(headerSources, it.geodataSources))
                        }
                        require(parsed.isNotEmpty()) { "No server links found in the response" }

                        // The avatar rides the same refresh; its download happens outside
                        // the transaction — the DB is not held open over the network.
                        val logoPath = refreshLogo(id, metadata.logoUrl, previousPath = entity.logoPath)
                        val updated = db.withTransaction {
                            val current = subscriptions.byId(id) ?: error("Subscription not found")
                            val old = profiles.bySubscriptionOnce(id)
                            val updated = current.copy(
                                name = metadata.title ?: current.name,
                                lastUpdateAttempt = attemptAt,
                                lastUpdateSuccess = attemptAt,
                                updateIntervalHours = metadata.updateIntervalHours,
                                uploadBytes = metadata.uploadBytes,
                                downloadBytes = metadata.downloadBytes,
                                totalBytes = metadata.totalBytes,
                                expireEpochSeconds = metadata.expireEpochSeconds,
                                logoPath = logoPath,
                                supportUrl = metadata.supportUrl,
                                webPageUrl = metadata.webPageUrl,
                                announcement = metadata.announcement,
                                lastError = null,
                            )
                            subscriptions.upsert(updated)
                            profiles.replaceProfiles(id, stamped(parsed, id, old))
                            updated
                        }
                        slop.miho.chumpy.widget.OrbWidget.tell(context)
                        scheduleAutoUpdate(updated)
                        Log.i(TAG, "Updated subscription $id: ${parsed.size} profiles")
                        updated
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        // The failure lands on the card, not in a toast that is gone in a second.
                        subscriptions.setUpdateError(id, attemptAt, e.message ?: e.javaClass.simpleName)
                        throw e
                    }
                }.onFailure { logFailure("update", id, it) }
            }
        }

    suspend fun prepareGeodata(
        profile: ProfileEntity,
        config: String,
        importedRouting: Boolean,
        geodataOverrides: Map<String, String> = emptyMap(),
        geodataSourceOverrides: Map<String, String> = emptyMap(),
    ): String =
        slop.miho.chumpy.data.GeodataFiles.prepare(
            context,
            config,
            profile.geodataSources,
            importedRouting,
            fetcher::fetchGeodata,
            geodataOverrides,
            geodataSourceOverrides,
            fetcher::fetchGeodataCatalog,
        )

    suspend fun fetchCustomGeodata(url: String, target: java.io.File) = fetcher.fetchGeodata(url, target)

    suspend fun fetchCustomGeodataCatalog(url: String, target: java.io.File, onProgress: (Int?) -> Unit = {}) =
        fetcher.fetchGeodataCatalogWithProgress(url, target, onProgress)

    suspend fun deleteSubscription(id: String) = withContext(Dispatchers.IO) {
        subscriptions.delete(id)
        slop.miho.chumpy.widget.OrbWidget.tell(context)
        logoFile(id).delete()
        WorkManager.getInstance(context).cancelUniqueWork(WORK_PREFIX + id)
        Log.i(TAG, "Deleted subscription $id")
    }

    suspend fun setSubscriptionAutoUpdate(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        subscriptions.byId(id)?.let { sub ->
            subscriptions.setAutoUpdate(id, enabled)
            if (enabled) scheduleAutoUpdate(sub.copy(autoUpdate = true)) else {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_PREFIX + id)
            }
        }
    }

    /**
     * Manual import: one or more share links (one per line), a WireGuard .conf body, or
     * a whole raw Xray client config — object or array — whose proxy outbounds become
     * the group's rows. Returns the number of profiles actually stored — duplicates are
     * skipped.
     */
    suspend fun addManualProfiles(text: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val drafts = SubscriptionParser.parse(text)
            require(drafts.isNotEmpty()) { "No recognizable server link found" }
            db.withTransaction {
                val old = profiles.bySubscriptionOnce(null)
                // Reuse subscription matching so multiple aliases in one file do not
                // overwrite each other, even when imported again in a different order.
                val incoming = stamped(drafts, null, old)
                val existing = old.mapTo(hashSetOf()) { it.id }
                val fresh = incoming.filter { it.id !in existing }
                val byId = incoming.associateBy { it.id }
                var changed = 0
                val updated = old.map { row ->
                    val draft = byId[row.id]
                    when {
                        draft != null && row.type == ProfileType.BALANCER -> row.copy(
                            balancerMembers = draft.balancerMembers, routingRules = draft.routingRules, geodataSources = draft.geodataSources,
                        ).also { if (it != row) changed++ }
                        draft != null && row.hidden && !draft.hidden -> row.copy(
                            hidden = false, remarks = draft.remarks, sourceLink = draft.sourceLink,
                            routingRules = draft.routingRules, geodataSources = draft.geodataSources,
                        ).also { changed++ }
                        draft != null && (row.routingRules != draft.routingRules || row.geodataSources != draft.geodataSources) ->
                            row.copy(routingRules = draft.routingRules, geodataSources = draft.geodataSources).also { changed++ }
                        else -> row
                    }
                }
                if (fresh.isNotEmpty() || changed > 0) {
                    val nextOrder = (old.maxOfOrNull { it.order } ?: -1L) + 1
                    val combined = updated + fresh.mapIndexed { index, row ->
                        row.copy(order = nextOrder + index)
                    }
                    val referenced = combined.filter { it.type == ProfileType.BALANCER }.flatMap { it.balancerMemberKeys }.toSet()
                    profiles.replaceProfiles(null, combined.filter { !it.hidden || it.linkKey in referenced })
                }
                fresh.size + changed
            }
        }.onFailure { logFailure("import", null, it) }
    }

    suspend fun deleteManualProfile(id: String) = deleteManualProfiles(setOf(id))

    suspend fun deleteManualProfiles(ids: Set<String>) = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext
        db.withTransaction {
            val old = profiles.bySubscriptionOnce(null)
            val remaining = old.filterNot { it.id in ids }
            val referenced = remaining.filter { it.type == ProfileType.BALANCER }
                .flatMap { it.balancerMemberKeys }.toSet()
            val retained = old.filter { it.id in ids && it.linkKey in referenced }
                .map { it.copy(hidden = true) }
            profiles.replaceProfiles(null, (remaining + retained).filter { !it.hidden || it.linkKey in referenced })
        }
        slop.miho.chumpy.widget.OrbWidget.tell(context)
    }

    /** Drops every standalone profile at once — the group's own delete. */
    suspend fun deleteManualProfiles() = withContext(Dispatchers.IO) {
        profiles.replaceProfiles(null, emptyList())
        slop.miho.chumpy.widget.OrbWidget.tell(context)
    }

    /** Stores a measured ping on a profile row, for the list and the home screen. */
    suspend fun setProfileDelays(results: List<Pair<String, Long?>>, testedAt: Long) =
        withContext(Dispatchers.IO) {
            db.withTransaction { results.forEach { (id, delay) -> profiles.setDelay(id, delay, testedAt) } }
        }

    suspend fun setProfileDelay(id: String, delayMillis: Long?, testedAt: Long) =
        withContext(Dispatchers.IO) { profiles.setDelay(id, delayMillis, testedAt) }

    /** Marks a row as just used — the pick that made it the connect's profile. */
    suspend fun setProfileLastUsed(id: String, usedAt: Long) =
        withContext(Dispatchers.IO) { profiles.setLastUsed(id, usedAt) }

    suspend fun pinnedProfiles(): List<ProfileEntity> = withContext(Dispatchers.IO) { profiles.pinnedProfiles() }

    /** Pins or unpins a row — a targeted update, the row's identity untouched. */
    suspend fun setProfilePinned(id: String, pinned: Boolean) =
        withContext(Dispatchers.IO) {
            profiles.setPinned(id, pinned)
            slop.miho.chumpy.widget.OrbWidget.tell(context)
        }

    /** Hides or reveals a row from the list — a targeted update, the row's identity untouched. */
    suspend fun setProfileConcealed(id: String, concealed: Boolean) =
        withContext(Dispatchers.IO) {
            profiles.setConcealed(id, concealed)
            slop.miho.chumpy.widget.OrbWidget.tell(context)
        }

    /** Pins or unpins a subscription — a targeted update, the row's metadata untouched. */
    suspend fun setSubscriptionPinned(id: String, pinned: Boolean) =
        withContext(Dispatchers.IO) { subscriptions.setPinned(id, pinned) }

    /** Saves the row's request identity without touching metadata or profile rows. */
    suspend fun setSubscriptionRequestSettings(id: String, settings: SubscriptionRequestSettings) =
        withContext(Dispatchers.IO) {
            subscriptions.setRequestSettings(
                id = id,
                spoofMode = settings.spoofMode?.name,
                sendHwid = settings.sendHwid,
                appVersion = settings.appVersion,
                userAgent = settings.userAgent,
                userId = settings.userId,
                hwid = settings.hwid,
                os = settings.os,
                osVersion = settings.osVersion,
                deviceModel = settings.deviceModel,
                locale = settings.locale,
            )
        }

    /**
     * Stamps the drafts as rows: identity, ownership, order and — where the linkKey
     * matches an old row of the same subscription — the old id, ping and its timestamp.
     */
    private fun stamped(
        drafts: List<ProfileEntity>,
        subscriptionId: String?,
        oldProfiles: List<ProfileEntity>,
    ): List<ProfileEntity> {
        val keys = drafts.map { it.computeLinkKey() }
        val available = oldProfiles.groupBy { it.linkKey }.mapValues { it.value.toMutableList() }
        val matched = arrayOfNulls<ProfileEntity>(drafts.size)
        // Match all names before falling back to endpoints, so aliases keep independent
        // IDs, selection, ping and visibility across refreshes and older imports migrate.
        for (exactRules in listOf(true, false)) {
            drafts.forEachIndexed { index, draft ->
                if (matched[index] != null) return@forEachIndexed
                val candidates = available[keys[index]] ?: return@forEachIndexed
                val old = candidates.firstOrNull {
                    it.remarks == draft.remarks && (!exactRules ||
                        it.routingRules == draft.routingRules && it.geodataSources == draft.geodataSources &&
                            it.balancerMembers == draft.balancerMembers)
                } ?: return@forEachIndexed
                matched[index] = old
                candidates.remove(old)
            }
        }
        return drafts.mapIndexed { index, draft ->
            val key = keys[index]
            val old = matched[index] ?: available[key]?.removeFirstOrNull()
            draft.copy(
                id = old?.id ?: UUID.randomUUID().toString(),
                subscriptionId = subscriptionId,
                order = index.toLong(),
                remarks = draft.remarks.ifEmpty { old?.remarks.orEmpty() },
                linkKey = key,
                testDelayMillis = old?.testDelayMillis,
                lastTestAt = old?.lastTestAt,
                // The last use rides the identity like the ping does: the chip's
                // "last used" order keeps its memory through whatever ships next.
                lastUsedAt = old?.lastUsedAt,
                // The pin rides the identity like the ping does: a server the user
                // pinned stays pinned through whatever the panel ships next.
                pinned = old?.pinned ?: false,
                // The hide rides it too: a server the user hid stays out of sight
                // through whatever the panel ships next.
                concealed = old?.concealed ?: false,
            )
        }
    }

    /**
     * Some panels answer a subscription URL with a single URL line — a nested
     * subscription. One level of expansion, Hiddify-style, covers the panels that do it.
     * The second fetch dresses up the same way the first did — the fingerprint is global.
     */
    private suspend fun fetchWithNestedExpansion(
        url: String,
        requestSettings: SubscriptionRequestSettings,
    ): Pair<String, SubscriptionMetadata> {
        val first = fetcher.fetch(url, requestSettings)
        val nested = SubscriptionParser.isNestedSubscriptionUrl(first.body)
            ?.takeIf { it != url }
            ?: return first.body to first.metadata
        Log.d(TAG, "Subscription is nested; following one level")
        val second = fetcher.fetch(nested, requestSettings)
        // The nested response is the real one: its sources override the outer's per key.
        return second.body to second.metadata.copy(
            title = second.metadata.title ?: first.metadata.title,
            logoUrl = second.metadata.logoUrl ?: first.metadata.logoUrl,
            updateIntervalHours = second.metadata.updateIntervalHours ?: first.metadata.updateIntervalHours,
            geodataSources = GeodataSources.merge(first.metadata.geodataSources, second.metadata.geodataSources),
            supportUrl = second.metadata.supportUrl ?: first.metadata.supportUrl,
            webPageUrl = second.metadata.webPageUrl ?: first.metadata.webPageUrl,
            announcement = second.metadata.announcement ?: first.metadata.announcement,
        )
    }

    /** The logo's own home: files/subscription-logos/<id>.img. */
    private fun logoFile(id: String) = java.io.File(java.io.File(context.filesDir, "subscription-logos"), "$id.img")

    /**
     * Brings the card's avatar in line with the panel's `profile-logo` header, called on
     * every refresh. A missing, empty or non-URL header clears the logo — the default
     * tile — as does a body that is not PNG, GIF or SVG. A download that merely fails
     * (the network's fault, not the panel's) keeps the last good one.
     * Returns the path the row should carry, or null for the default tile.
     */
    private suspend fun refreshLogo(id: String, logoUrl: String?, previousPath: String?): String? {
        val parsed = logoUrl?.let { fetcher.parseLogoUrl(it) }
        if (parsed == null) {
            previousPath?.let { logoFile(id).delete() }
            return null
        }
        return try {
            val bytes = fetcher.fetchLogo(parsed)
            if (!isLogoBytes(bytes)) {
                previousPath?.let { logoFile(id).delete() }
                return null
            }
            val file = logoFile(id)
            val result = slop.miho.chumpy.data.ImportedFile.replace(
                file, bytes.inputStream(), bytes.size.toLong(),
            ) { it.length() == bytes.size.toLong() }
            if (result != slop.miho.chumpy.data.ImportedFile.Result.SUCCESS) return previousPath
            file.absolutePath
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Logo download failed, keeping the previous one: ${e.message}")
            previousPath
        }
    }

    /** PNG by its signature, SVG by its angle bracket — the two formats the tile renders. */
    private fun isLogoBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        if (png) return true
        if (bytes.size >= 13 && bytes[0] == 'G'.code.toByte()) {
            val signature = String(bytes, 0, 6, Charsets.US_ASCII)
            if (signature == "GIF87a" || signature == "GIF89a") {
                fun dimension(i: Int) = (bytes[i].toInt() and 255) or ((bytes[i + 1].toInt() and 255) shl 8)
                return dimension(6) in 1..1024 && dimension(8) in 1..1024
            }
        }
        val head = String(bytes, 0, minOf(256, bytes.size), Charsets.UTF_8).trimStart()
        return head.startsWith("<")
    }

    private fun scheduleAutoUpdate(subscription: SubscriptionEntity, justFetched: Boolean = false) {
        if (!subscription.autoUpdate) return
        val hours = (subscription.updateIntervalHours?.toLong() ?: DEFAULT_UPDATE_HOURS)
            .coerceIn(MIN_UPDATE_HOURS, MAX_UPDATE_HOURS)
        val request = PeriodicWorkRequestBuilder<SubscriptionUpdateWorker>(hours, TimeUnit.HOURS)
            .apply { if (justFetched) setInitialDelay(hours, TimeUnit.HOURS) }
            .setInputData(workDataOf(SubscriptionUpdateWorker.KEY_SUBSCRIPTION_ID to subscription.id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK_PREFIX + subscription.id, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private fun logFailure(operation: String, id: String?, e: Throwable) {
        if (e is CancellationException) throw e
        Log.w(TAG, "Subscription $operation failed (id=${id ?: "new"}): ${e.message}")
    }
}
