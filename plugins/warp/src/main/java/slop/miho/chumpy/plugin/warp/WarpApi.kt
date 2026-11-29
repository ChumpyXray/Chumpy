package slop.miho.chumpy.plugin.warp

import android.util.Base64
import com.wireguard.crypto.KeyPair
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

object WarpApi {
    private const val BASE = "https://api.cloudflareclient.com/v0a2158/reg"

    // the api answers v4 endpoints with port 0 and clients dial 2408
    private const val ENDPOINT_PORT = 2408

    private val client = OkHttpClient()

    fun register(): WarpAccount {
        val keys = KeyPair()
        val body = JSONObject()
            .put("key", keys.publicKey.toBase64())
            .put("install_id", "")
            .put("fcm_token", "")
            .put("tos", Instant.now().toString())
            .put("model", "PC")
            .put("serial_number", "")
            .put("locale", "en_US")
        val request = Request.Builder()
            .url(BASE)
            .clientHeaders()
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val json = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Registration failed with HTTP ${response.code}")
            JSONObject(response.body.string())
        }
        val config = json.getJSONObject("config")
        val peer = config.getJSONArray("peers").getJSONObject(0)
        val addresses = config.getJSONObject("interface").getJSONObject("addresses")
        val clientId = Base64.decode(config.getString("client_id"), Base64.DEFAULT)
        return WarpAccount(
            id = json.getString("id"),
            token = json.getString("token"),
            privateKey = keys.privateKey.toBase64(),
            peerPublicKey = peer.getString("public_key"),
            // an ip endpoint keeps the lookup off the physical network
            endpoint = peer.getJSONObject("endpoint").getString("v4").substringBeforeLast(':') + ":$ENDPOINT_PORT",
            addressV4 = addresses.getString("v4"),
            addressV6 = addresses.optString("v6"),
            reserved = clientId.map { it.toInt() and 0xff },
        )
    }

    fun delete(account: WarpAccount) {
        val request = Request.Builder()
            .url("$BASE/${account.id}")
            .clientHeaders()
            .header("Authorization", "Bearer ${account.token}")
            .delete()
            .build()
        client.newCall(request).execute().close()
    }

    private fun Request.Builder.clientHeaders() = this
        .header("User-Agent", "okhttp/3.12.1")
        .header("CF-Client-Version", "a-6.10-2158")
}
