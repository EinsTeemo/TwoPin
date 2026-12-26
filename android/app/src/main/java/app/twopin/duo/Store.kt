package app.twopin.duo

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Base64

data class AppState(
    val pairing: Pairing? = null,
    val name: String = "",
    val interval: Int = 10,
    val sharing: Boolean = false,
    val lastSent: Long = 0,
    val sendProblem: String? = null,
)

/** Settings in the app's private storage, shared by the screen and the background service. */
object Store {
    val INTERVALS = listOf(5, 10, 15, 20)

    private lateinit var prefs: SharedPreferences
    private val flow = MutableStateFlow(AppState())
    val state: StateFlow<AppState> get() = flow

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences("twopin", Context.MODE_PRIVATE)
        val url = prefs.getString("url", null)
        val pairing = url?.let {
            Pairing(
                it, prefs.getString("token", "")!!,
                Base64.getDecoder().decode(prefs.getString("key", "")), prefs.getString("role", "a")!!,
            )
        }
        flow.value = AppState(
            pairing, prefs.getString("name", "")!!, prefs.getInt("interval", 10),
            prefs.getBoolean("sharing", false), prefs.getLong("lastSent", 0),
        )
    }

    @Synchronized
    fun update(change: (AppState) -> AppState) {
        val s = change(flow.value)
        flow.value = s
        prefs.edit().apply {
            putString("url", s.pairing?.url)
            putString("token", s.pairing?.token)
            putString("key", s.pairing?.key?.let { Base64.getEncoder().encodeToString(it) })
            putString("role", s.pairing?.role)
            putString("name", s.name)
            putInt("interval", s.interval)
            putBoolean("sharing", s.sharing)
            putLong("lastSent", s.lastSent)
        }.apply()
    }
}
