package cn.yuketang.multisign

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class AccountRepository(context: Context) {
    private val secureStore = SecureStore(context.applicationContext)

    @Synchronized
    fun load(): List<Account> {
        val raw = secureStore.readAccountsBlob() ?: return emptyList()
        val array = JSONArray(raw)
        return buildList {
            for (index in 0 until array.length()) {
                add(fromJson(array.getJSONObject(index)))
            }
        }
    }

    @Synchronized
    fun save(accounts: List<Account>) {
        val array = JSONArray()
        accounts.forEach { array.put(toJson(it)) }
        secureStore.writeAccountsBlob(array.toString())
    }

    fun checkOnLaunch(): Boolean = secureStore.checkOnLaunch()

    fun setCheckOnLaunch(enabled: Boolean) = secureStore.setCheckOnLaunch(enabled)

    private fun toJson(account: Account): JSONObject = JSONObject().apply {
        put("id", account.id)
        put("region", account.region.name)
        put("identifier", account.identifier)
        put("displayName", account.displayName)
        put("profileName", account.profileName)
        put("password", account.password)
        put("enabled", account.enabled)
        put("loginPaused", account.loginPaused)
        put("state", account.state.name)
        put("stateMessage", account.stateMessage)
        put("lastCheckedAt", account.lastCheckedAt)
        put("session", JSONObject().apply {
            put("cookies", account.session.cookies)
            put("userId", account.session.userId)
            put("savedAt", account.session.savedAt)
        })
    }

    private fun fromJson(json: JSONObject): Account {
        val sessionJson = json.optJSONObject("session") ?: JSONObject()
        return Account(
            id = json.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
            region = Region.fromName(json.optString("region")),
            identifier = json.optString("identifier"),
            displayName = json.optString("displayName"),
            profileName = json.optString("profileName"),
            password = json.optString("password"),
            enabled = json.optBoolean("enabled", true),
            loginPaused = json.optBoolean("loginPaused", false),
            session = Session(
                cookies = sessionJson.optString("cookies"),
                userId = sessionJson.optString("userId"),
                savedAt = sessionJson.optLong("savedAt")
            ),
            state = runCatching { SessionState.valueOf(json.optString("state")) }
                .getOrDefault(SessionState.UNKNOWN),
            stateMessage = json.optString("stateMessage"),
            lastCheckedAt = json.optLong("lastCheckedAt")
        )
    }
}

