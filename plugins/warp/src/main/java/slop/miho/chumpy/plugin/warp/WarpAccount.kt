package slop.miho.chumpy.plugin.warp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class WarpAccount(
    val id: String,
    val token: String,
    val privateKey: String,
    val peerPublicKey: String,
    val endpoint: String,
    val addressV4: String,
    val addressV6: String,
    val reserved: List<Int>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("token", token)
        .put("private_key", privateKey)
        .put("peer_public_key", peerPublicKey)
        .put("endpoint", endpoint)
        .put("address_v4", addressV4)
        .put("address_v6", addressV6)
        .put("reserved", JSONArray(reserved))

    companion object {
        fun fromJson(json: JSONObject) = WarpAccount(
            id = json.getString("id"),
            token = json.getString("token"),
            privateKey = json.getString("private_key"),
            peerPublicKey = json.getString("peer_public_key"),
            endpoint = json.getString("endpoint"),
            addressV4 = json.getString("address_v4"),
            addressV6 = json.optString("address_v6"),
            reserved = json.getJSONArray("reserved").let { array -> (0 until array.length()).map(array::getInt) },
        )
    }
}

object WarpStore {
    private const val PREFS = "warp"
    private const val KEY_ACCOUNT = "account"

    fun load(context: Context): WarpAccount? = prefs(context).getString(KEY_ACCOUNT, null)
        ?.let { runCatching { WarpAccount.fromJson(JSONObject(it)) }.getOrNull() }

    fun save(context: Context, account: WarpAccount) {
        prefs(context).edit().putString(KEY_ACCOUNT, account.toJson().toString()).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ACCOUNT).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
