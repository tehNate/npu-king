package com.batchdaddy.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.batchdaddy.Prefs
import com.batchdaddy.net.BatchApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

private val MkGold = Color(0xFFF5C518)
private val MkDim = Color(0xFF8B949E)
private val MkCard = Color(0xFF161B22)
private val MkBlue = Color(0xFF58A6FF)
private val MkGreen = Color(0xFF3FB950)
private val MkRed = Color(0xFFF85149)

private fun workerHeaders(prefs: Prefs): Map<String, String> {
    if (prefs.workerId.isBlank() || prefs.apiToken.isBlank()) return emptyMap()
    return mapOf("X-Worker-Id" to prefs.workerId, "X-Worker-Token" to prefs.apiToken)
}

private fun modelDockHeaders(prefs: Prefs): Map<String, String> {
    if (prefs.accountToken.isNotBlank()) return mapOf("X-Account-Token" to prefs.accountToken)
    return workerHeaders(prefs)
}

private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(1024 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

@Composable
fun MarketPanel(prefs: Prefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var projects by remember { mutableStateOf(JSONArray()) }
    var queue by remember { mutableStateOf(JSONArray()) }
    var pending by remember { mutableStateOf(JSONArray()) }
    var pools by remember { mutableStateOf(JSONArray()) }
    var models by remember { mutableStateOf(JSONArray()) }
    var invite by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Tap Refresh to load projects, pools and ModelDock models.") }
    var busy by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf("") }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            val wh = workerHeaders(prefs)
            try {
                val out = withContext(Dispatchers.IO) {
                    val p = api.rawRequest("GET", "/api/market/projects?limit=50", null, wh)
                    val q = if (wh.isNotEmpty()) api.rawRequest("GET", "/api/worker/queue", null, wh) else null
                    val pl = api.rawRequest("GET", "/api/market/pools", null, emptyMap())
                    val md = api.rawRequest("GET", "/api/modeldock/models?limit=50", null, modelDockHeaders(prefs))
                    Triple(p, q, Pair(pl, md))
                }
                val (p, q, rest) = out
                if (p.ok) projects = p.body.optJSONArray("projects") ?: JSONArray()
                if (q != null && q.ok) {
                    queue = q.body.optJSONArray("queue") ?: JSONArray()
                    pending = q.body.optJSONArray("pending") ?: JSONArray()
                } else {
                    queue = JSONArray(); pending = JSONArray()
                }
                if (rest.first.ok) pools = rest.first.body.optJSONArray("pools") ?: JSONArray()
                if (rest.second.ok) models = rest.second.body.optJSONArray("models") ?: JSONArray()
                status = "Projects: ${projects.length()} · Cart: ${queue.length()} · ModelDock: ${models.length()}" +
                    if (wh.isEmpty()) " · Start the worker to join projects / use the cart." else ""
            } catch (e: Exception) {
                status = "Refresh failed: ${e.message ?: e.javaClass.simpleName}"
            }
            busy = false
        }
    }

    fun addToCart(projectId: String) {
        val wh = workerHeaders(prefs)
        if (wh.isEmpty()) { status = "Start the worker once so it registers a worker identity (needed to join)."; return }
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            try {
                val body = JSONObject().put("project_id", projectId)
                val r = withContext(Dispatchers.IO) { api.rawRequest("POST", "/api/worker/queue", body, wh) }
                status = when {
                    r.status == 202 -> "Join request submitted — waiting for owner approval."
                    r.ok -> "Added to cart."
                    else -> "Join: " + r.body.optString("detail", "HTTP ${r.status}").take(220)
                }
            } catch (e: Exception) {
                status = "Add to cart failed: ${e.message}"
            }
            refresh()
        }
    }

    fun redeemInvite() {
        val code = invite.trim()
        if (code.isEmpty()) { status = "Enter an invite code first."; return }
        val wh = workerHeaders(prefs)
        if (wh.isEmpty()) { status = "Start the worker once first (worker identity needed to redeem invites)."; return }
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            try {
                val r = withContext(Dispatchers.IO) { api.rawRequest("POST", "/api/market/invites/redeem", JSONObject().put("code", code), wh) }
                if (r.ok) {
                    val title = r.body.optJSONObject("project")?.optString("title", "project") ?: "project"
                    status = "Joined private project '$title' and added it to your cart."
                    invite = ""
                } else {
                    status = "Invite: " + r.body.optString("detail", "HTTP ${r.status}").take(220)
                }
            } catch (e: Exception) {
                status = "Invite failed: ${e.message}"
            }
            refresh()
        }
    }

    fun removeFromQueue(projectId: String) {
        val wh = workerHeaders(prefs)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { BatchApi(prefs.serverUrl).rawRequest("DELETE", "/api/worker/queue/$projectId", null, wh) }
            } catch (_: Exception) {}
            refresh()
        }
    }

    fun joinPool(slug: String) {
        val wh = workerHeaders(prefs)
        if (wh.isEmpty()) { status = "Start the worker once first."; return }
        if (prefs.payoutAddress.isBlank()) { status = "Set your SS58 payout address in Connect settings first."; return }
        scope.launch {
            try {
                val body = JSONObject().put("worker_id", prefs.workerId).put("token", prefs.apiToken).put("payout_address", prefs.payoutAddress)
                val r = withContext(Dispatchers.IO) { BatchApi(prefs.serverUrl).rawRequest("POST", "/api/companies/$slug/join", body) }
                status = if (r.ok) "Joined pool $slug." else "Join pool: " + r.body.optString("detail", "HTTP ${r.status}").take(220)
            } catch (e: Exception) {
                status = "Join pool failed: ${e.message}"
            }
            refresh()
        }
    }

    fun downloadModel(model: JSONObject) {
        val id = model.optString("id")
        val files = model.optJSONArray("files") ?: JSONArray()
        if (files.length() == 0) { status = "Model has no published files."; return }
        if (downloading.isNotBlank()) return
        downloading = id
        status = "Downloading $id…"
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            val headers = modelDockHeaders(prefs)
            val base = File(context.getExternalFilesDir(null), "modeldock/$id")
            var okAll = true
            var msg = "Installed $id"
            try {
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val name = f.optString("name", "model.gguf")
                    val sha = f.optString("sha256", "")
                    val size = f.optLong("size", 0L)
                    val url = f.optString("download_url", "")
                    if (url.isBlank()) continue
                    val dest = File(base, name)
                    val got = withContext(Dispatchers.IO) { api.downloadFile(url, dest, headers) }
                    val digest = withContext(Dispatchers.IO) { sha256Hex(dest) }
                    if (got != size || !digest.equals(sha, ignoreCase = true)) {
                        okAll = false
                        msg = "Verification failed for $name (size/SHA-256 mismatch)"
                        dest.delete()
                        break
                    }
                    status = "Downloaded $name (${got / 1048576.0} MB) ✓"
                }
            } catch (e: Exception) {
                okAll = false
                msg = "Download failed: ${e.message ?: e.javaClass.simpleName}"
            }
            status = if (okAll) "$msg → ${base.absolutePath}" else msg
            downloading = ""
        }
    }

    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MkCard)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("BatchBay — Projects, Cart & ModelDock", fontWeight = FontWeight.Bold, color = MkGold, fontSize = 16.sp)
            Text("Browse joinable projects and pools by job type (OCR, Research, Data Compilation, Crawling, …), redeem private-project invite codes, add work to your cart (queue), and download pool/public models from ModelDock. No payments.", color = MkDim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { refresh() }, enabled = !busy) { Text(if (busy) "Loading…" else "Refresh", fontSize = 12.sp) }
                OutlinedButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prefs.serverUrl.trimEnd('/') + "/profile")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {}
                }) { Text("My profile ↗", fontSize = 12.sp) }
            }
            Text(status, color = MkDim, fontSize = 12.sp)

            Text("Private project invite code", color = MkGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = invite, onValueChange = { invite = it }, modifier = Modifier.weight(1f),
                    label = { Text("BD-XXXX-XXXX", fontSize = 11.sp) }, singleLine = true)
                Button(onClick = { redeemInvite() }, enabled = invite.isNotBlank()) { Text("Redeem → cart", fontSize = 11.sp) }
            }

            if (queue.length() > 0 || pending.length() > 0) {
                Text("Your cart / queue (claimed first, in order)", color = MkGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                for (i in 0 until queue.length()) {
                    val q = queue.optJSONObject(i) ?: continue
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${i + 1}. ${q.optString("title")} — ${q.optString("status")} · ${q.optInt("tasks_open", 0)} open task(s) · ${q.optInt("stage_count", 0)} stage(s)",
                            modifier = Modifier.weight(1f), fontSize = 12.sp)
                        OutlinedButton(onClick = { removeFromQueue(q.optString("id")) }) { Text("Remove", fontSize = 10.sp, color = MkRed) }
                    }
                }
                for (i in 0 until pending.length()) {
                    val p = pending.optJSONObject(i) ?: continue
                    Text("⏳ ${p.optString("title")} — pending owner approval", color = MkGold, fontSize = 12.sp)
                }
            }

            if (projects.length() > 0) {
                Text("Joinable projects", color = MkGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                for (i in 0 until minOf(projects.length(), 12)) {
                    val p = projects.optJSONObject(i) ?: continue
                    val inCart = p.optBoolean("joined", false)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${p.optString("title")} [${p.optString("visibility")}]", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text("type: ${p.optString("category", "general_inference")} · ${p.optString("automation_mode", "one_shot")} · ${p.optString("join_policy")}", color = MkGold, fontSize = 11.sp)
                        Text("${p.optString("pool_name", p.optString("pool_slug", "—"))} · ${String.format(Locale.US, "%.2f", p.optDouble("reward_per_task", 0.0))} ${p.optString("coin_symbol", "BATCH")}/task · ${p.optInt("tasks_done", 0)}/${p.optInt("tasks_total", 0)} tasks",
                            color = MkDim, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val pid = p.optString("id")
                            val joined = inCart || p.optString("membership_status") == "active"
                            Button(onClick = { addToCart(pid) }, enabled = true,
                                colors = ButtonDefaults.buttonColors(containerColor = if (joined) Color(0xFF1F3F66) else Color(0xFF1F6FEB))) {
                                Text(if (joined) "Add to cart" else "Join & add to cart", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            if (pools.length() > 0) {
                Text("Company pools", color = MkGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                for (i in 0 until minOf(pools.length(), 6)) {
                    val pl = pools.optJSONObject(i) ?: continue
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${pl.optString("name")} (${pl.optString("slug")}) — ${pl.optInt("workers_active", 0)} workers · ${pl.optInt("open_projects", 0)} projects",
                            modifier = Modifier.weight(1f), fontSize = 11.sp, color = MkDim)
                        OutlinedButton(onClick = { joinPool(pl.optString("slug")) }) { Text("Join pool", fontSize = 10.sp) }
                    }
                }
            }

            if (models.length() > 0) {
                Text("ModelDock models (public + pool)", color = MkGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                for (i in 0 until minOf(models.length(), 10)) {
                    val m = models.optJSONObject(i) ?: continue
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${m.optString("name")} [${m.optString("visibility")}] ${m.optString("latest_version")}",
                            fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text("${String.format(Locale.US, "%.1f", m.optLong("size_bytes", 0L) / 1048576.0)} MB · ${m.optString("company_slug", "—")} · ${m.optString("license", "—")}",
                            color = MkDim, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { downloadModel(m) }, enabled = downloading.isBlank(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB))) {
                                Text(if (downloading == m.optString("id")) "Downloading…" else "Download to device", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
            Text("ModelDock files are saved under Android/data/com.batchdaddy/files/modeldock/<model>/ and SHA-256 verified. Encryption/key distribution is on the roadmap (TODO).", color = MkDim, fontSize = 10.sp)
        }
    }
}
