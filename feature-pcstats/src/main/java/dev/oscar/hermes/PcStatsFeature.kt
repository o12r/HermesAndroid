package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.UUID
import androidx.compose.runtime.Composable

data class PcStat(val cpu: Double?, val mem: Double?, val gpu: Double?, val ts: Long, val gpus: List<Pair<String, Double>> = emptyList(),
                  val power: PcPower? = null)

/** Optional feature: CPU/memory/GPU graphs of the PC, shown at the top of the PC page ("pc.top" slot). */
class PcStatsFeature : UiFeature {
    override val id = "pcstats"
    lateinit var hub: ChatController
    val store get() = hub.store
    override fun attach(hub: ChatController) { this.hub = hub }
    @Composable override fun Slot(vm: ChatViewModel, name: String) {
        if (name == "pc.top") { PcStatsBar(vm); PcRestartCard(vm) }
    }

    /** History per host: the PC page shows the active host's entries (see [pcStats]). */
    private val statsByHost = mutableStateMapOf<String, List<PcStat>>()
    private val powerByHost = mutableStateMapOf<String, List<PcPowerPoint>>()
    private fun activeId(): String = hub.activeHostId()

    /** PC resource samples (CPU/mem/GPU %) of the active host; keeps the last 300 points per host. */
    val pcStats: List<PcStat> get() = statsByHost[activeId()].orEmpty()
    /** PC resource samples of [hostId] (the stats bar polls every host's own history while it is shown). */
    suspend fun fetchPcStats(hostId: String = activeId()): PcStat? = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: return@withContext null
        runCatching {
            hub.relayFor(hostId).http.newCall(okhttp3.Request.Builder().url(hub.relayBaseOf(hostId).trimEnd('/') + "/pc/stats")
                .header("Authorization", "Bearer $key").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val j = JSONObject(r.body!!.string())
                    PcStat(j.optDoubleOrNull("cpu"), j.optDoubleOrNull("mem"), j.optDoubleOrNull("gpu"), j.optLong("ts", 0),
                        j.optJSONArray("gpus")?.let { a -> List(a.length()) { a.getJSONObject(it).let { g -> g.optString("name") to g.optDouble("util", 0.0) } } } ?: emptyList(),
                        PcPower.fromJson(j.optJSONObject("power")))
                }
        }.getOrNull()
    }
    fun addPcStat(s: PcStat, hostId: String = activeId()) { statsByHost[hostId] = (statsByHost[hostId].orEmpty() + s).takeLast(300) }

    /** Whole-PC power history, last 5 minutes (GET /pc/power/history) of the active host. */
    val pcPowerHistory: List<PcPowerPoint> get() = powerByHost[activeId()].orEmpty()
    fun setPcPowerHistory(v: List<PcPowerPoint>, hostId: String = activeId()) { powerByHost[hostId] = v }
    suspend fun fetchPcPowerHistory(hostId: String = activeId()): List<PcPowerPoint>? = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: return@withContext null
        runCatching {
            hub.relayFor(hostId).http.newCall(okhttp3.Request.Builder().url(hub.relayBaseOf(hostId).trimEnd('/') + "/pc/power/history")
                .header("Authorization", "Bearer $key").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    pcPowerHistoryFromJson(JSONArray(r.body!!.string()))
                }
        }.getOrNull()
    }

    /** Phone-triggered PC restart. True when the relay accepted it and, for relay/tray (the relay goes down), it answers /health again within 60 s. */
    suspend fun restartPc(t: PcRestart.Target, hostId: String = activeId()): Boolean = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: return@withContext false
        val base = hub.relayBaseOf(hostId)
        val http = hub.relayFor(hostId).http
        if (!PcRestart.request(http, base, key, t)) return@withContext false
        if (t == PcRestart.Target.GATEWAY) true // the relay stays up: nothing to wait for
        else PcRestart.waitHealthy(http, base, afterMs = 3000)
    }

    /** Phone-triggered PC reboot or shutdown (the PC goes down in 15 s). True when the relay accepted it. */
    suspend fun powerPc(t: PcRestart.PowerTarget, hostId: String = activeId()): Boolean = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: return@withContext false
        PcRestart.power(hub.relayFor(hostId).http, hub.relayBaseOf(hostId), key, t)
    }

    /** Cancels a pending PC reboot or shutdown. True when the relay accepted the cancel. */
    suspend fun abortPowerPc(hostId: String = activeId()): Boolean = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: return@withContext false
        PcRestart.powerAbort(hub.relayFor(hostId).http, hub.relayBaseOf(hostId), key)
    }
}

val ChatController.pcs: PcStatsFeature get() = feature<PcStatsFeature>()!!
