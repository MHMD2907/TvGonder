// v0.60 – 2026-12-10: cihaz adı değişince sıradaki etiketler güncellenir; önceki v0.59: tek dosyayı sıradan çıkarma; önceki v0.58: her dosya gönderildiği anda seçili olan TV'ye gider (sonradan başka TV seçilse de)
// önceki: v0.57 – gönderim kuyruğu: TV kapalıyken gönderilen dosyalar telefonda bekler, TV açılınca kendiliğinden gider (uygulama kapalıyken de)
package com.onur.tvgonder

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * TV'ye ulaşılamayan gönderimler: dosyanın bir kopyası telefonda (uygulamanın kendi klasöründe) saklanır,
 * TV açılınca sırayla gönderilir ve kopya silinir. Uygulama kapalıyken de WorkManager ile denenir.
 */
object SendQueue {
    data class Item(val id: String, val name: String, val path: String, val folder: String, val withDate: Boolean, val at: Long, val tk: String = "", val tn: String = "")

    /** Bekleyen dosya sayısı (ekranda gösterilir). */
    val count = MutableStateFlow(0)
    /** Son başarıyla gönderilen kuyruk kimlikleri (ekrandaki satırları "Gönderildi" yapmak için). */
    val sent = MutableStateFlow<Set<String>>(emptySet())

    private val lock = Mutex()
    private fun prefs(c: Context) = c.getSharedPreferences("sendq", Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.filesDir, "queue").apply { mkdirs() }

    fun list(c: Context): List<Item> = runCatching {
        val a = JSONArray(prefs(c).getString("items", "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Item(o.getString("id"), o.getString("name"), o.getString("path"), o.getString("folder"), o.optBoolean("withDate", true), o.optLong("at"), o.optString("tk"), o.optString("tn"))
        }.filter { File(it.path).exists() }
    }.getOrDefault(emptyList())

    private fun save(c: Context, items: List<Item>) {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("path", it.path).put("folder", it.folder).put("withDate", it.withDate).put("at", it.at).put("tk", it.tk).put("tn", it.tn)) }
        prefs(c).edit().putString("items", a.toString()).apply()
        count.value = items.size
    }

    fun refresh(c: Context) { count.value = list(c).size }

    /** Dosyanın kopyasını kuyruğa alır (arka planda çağrılır). Dönen: kuyruk kimliği. */
    fun add(c: Context, uri: Uri, folder: String, name: String, withDate: Boolean): String {
        val id = UUID.randomUUID().toString()
        val d = File(dir(c), id).apply { mkdirs() }
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "dosya" }
        val f = File(d, safe)
        (c.contentResolver.openInputStream(uri) ?: error("Dosya okunamadı")).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        val st = Store(c)
        val items = list(c) + Item(id, safe, f.absolutePath, folder, withDate, System.currentTimeMillis(), st.tvToken ?: "", st.tvName)
        save(c, items)
        schedule(c)
        return id
    }

    /** Cihaza yeni isim verilince sıradaki dosyaların etiketini günceller. */
    fun rename(c: Context, token: String, name: String) {
        save(c, list(c).map { if (it.tk == token) it.copy(tn = name) else it })
        count.value = list(c).size; sent.value = sent.value + "rename-${System.nanoTime()}"
    }

    /** Tek dosyayı sıradan çıkarır. */
    fun remove(c: Context, id: String) {
        File(dir(c), id).deleteRecursively()
        val left = list(c).filter { it.id != id }
        save(c, left)
        count.value = left.size
    }

    /** Kuyruğu boşaltır (kopyalar silinir). */
    fun clear(c: Context) {
        dir(c).deleteRecursively()
        save(c, emptyList())
        runCatching { WorkManager.getInstance(c).cancelUniqueWork(WORK) }
    }

    /**
     * Bekleyenleri sırayla göndermeyi dener (arka planda). TV'ye ulaşılamazsa ilk hatada durur.
     * Dönen: kuyrukta kalan dosya sayısı.
     */
    suspend fun flush(c: Context): Int = lock.withLock {
        val store = Store(c)
        val targets = store.targets()
        val failed = mutableSetOf<String>() // bu turda ulaşılamayan TV'ler
        val done = mutableSetOf<String>()
        try {
            for (it in list(c)) {
                // Dosya, gönderildiği anda seçili olan TV'ye gider; o TV artık listede yoksa seçili TV'ye.
                val t = targets.firstOrNull { x -> it.tk.isNotEmpty() && x.token == it.tk }
                    ?: targets.firstOrNull { x -> x.token == store.tvToken } ?: continue
                if (t.token in failed) continue
                val f = File(it.path)
                val r = runCatching { TvClient(store, t).upload(c, Uri.fromFile(f), it.folder, it.withDate) }
                if (r.isFailure) { failed += t.token; continue }
                done += it.id
                store.addHistory(Sent("file", it.name, Uri.fromFile(f).toString(), t.name, System.currentTimeMillis()))
                File(dir(c), it.id).deleteRecursively()
                save(c, list(c).filter { x -> x.id != it.id })
            }
        } finally {
            if (done.isNotEmpty()) sent.value = sent.value + done
        }
        val left = list(c).size
        count.value = left
        left
    }

    private const val WORK = "tvgonder-sendq"

    /** Uygulama kapalıyken de denensin: ağ varken çalışan arka plan işi. */
    fun schedule(c: Context) {
        if (list(c).isEmpty()) return
        val req = OneTimeWorkRequestBuilder<Worker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 60, TimeUnit.SECONDS)
            .build()
        runCatching { WorkManager.getInstance(c).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req) }
    }

    /** ~8 dakika boyunca 20 sn'de bir dener; bitmediyse daha sonra yeniden çalışır. */
    class Worker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
        override suspend fun doWork(): Result {
            val end = System.currentTimeMillis() + 8 * 60_000
            while (System.currentTimeMillis() < end) {
                if (runCatching { flush(applicationContext) }.getOrDefault(1) == 0) return Result.success()
                delay(20_000)
            }
            return if (list(applicationContext).isEmpty()) Result.success() else Result.retry()
        }
    }
}
