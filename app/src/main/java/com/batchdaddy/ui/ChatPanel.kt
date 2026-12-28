package com.batchdaddy.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.batchdaddy.Prefs
import com.batchdaddy.llm.ModelManager
import com.batchdaddy.llm.QwenRuntime
import com.batchdaddy.llm.QwenTokenCallback
import com.batchdaddy.net.BatchApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private val ChatGold = Color(0xFFF5C518)
private val ChatDim = Color(0xFF8B949E)
private val ChatCard = Color(0xFF161B22)
private val ChatRed = Color(0xFFF85149)
private val ChatGreen = Color(0xFF3FB950)
private val ChatBlue = Color(0xFF58A6FF)

private const val CHAT_SPEC_VERSION = "0.11.0"

private val CHAT_SCHEMA =
    "BatchPlan v1 JSON: {\"version\":1,\"title\":str,\"summary\":str,\"category\":\"ocr|research|data_compilation|crawling|data_extraction|summarization|classification|translation|model_evaluation|model_training|general_inference|compute_benchmark\",\"automation_mode\":\"one_shot|standing|scheduled|crawler\",\"company_slug\":str," +
        "\"inputs\":[{\"id\":str,\"kind\":\"items\"|\"files\"|\"text\",\"label\":str,\"hint\":str}]," +
        "\"stages\":[{\"id\":str,\"name\":str,\"job_type\":\"LLM_GENERATE\"|\"DOC_OCR_ANALYZE\"," +
        "\"mode\":\"feed\"|\"batch\",\"input_ref\":str?,\"items\":[str]?," +
        "\"inputs_from\":{\"stage\":str,\"wiring\":\"each_item\"|\"merge_text\"}?,\"instructions\":str," +
        "\"system_prompt\":str?,\"model_id\":\"qwen3.5-0.8b\",\"max_tokens\":int?," +
        "\"temperature\":number?,\"top_p\":number?,\"required_caps\":[str]?," +
        "\"backend_weights\":{str:number}?,\"timeout_s\":int?}]}. " +
        "Stages run in order; a stage either takes items from input_ref / items, or from the previous stage via inputs_from. " +
        "DOC_OCR_ANALYZE stages need files; LLM_GENERATE stages need items (one prompt/task per item). " +
        "Keep plans small, linear and concrete. Do not invent task_count or rewards (the tracker computes them). Do not include secrets."

private val CHAT_SYSTEM_PROMPT =
    "You are BatchDaddy, the assistant for the BatchDaddy distributed compute network on CoCo (BATCH). " +
        "Be concise, accurate and practical. When the user asks for work at scale (batch jobs, OCR or analysis of many documents, " +
        "summarizing/classifying lists of items, multi-step pipelines), briefly explain your approach and include ONE fenced " +
        "```batchplan code block containing only valid JSON that follows this schema: $CHAT_SCHEMA " +
        "If inputs are missing, ask for them or declare them in inputs[] instead of inventing content. " +
        "For normal questions just answer without a batchplan."

private data class ChatMsg(
    val id: String,
    val role: String,
    val content: String,
    val status: String = "done",
    val meta: String = "",
    val error: String = "",
)

private data class PlanSegment(val isPlan: Boolean, val text: String = "", val plan: JSONObject? = null)

private fun splitPlans(text: String): List<PlanSegment> {
    val out = ArrayList<PlanSegment>()
    val re = Regex("```batchplan\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    var pos = 0
    for (m in re.findAll(text)) {
        val before = text.substring(pos, m.range.first).trim()
        if (before.isNotEmpty()) out.add(PlanSegment(false, before))
        val raw = m.groupValues[1].trim()
        val plan = try { JSONObject(raw) } catch (_: Exception) { null }
        if (plan != null && plan.has("stages")) out.add(PlanSegment(true, plan = plan))
        else out.add(PlanSegment(false, "```\n$raw\n```"))
        pos = m.range.last + 1
    }
    val tail = text.substring(pos).trim()
    if (tail.isNotEmpty() || out.isEmpty()) out.add(PlanSegment(false, tail))
    return out
}

private fun loadChatState(prefs: Prefs): Pair<List<ChatMsg>, String> {
    val raw = prefs.chatHistoryJson
    if (raw.isBlank()) return Pair(emptyList(), "")
    return try {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("messages") ?: JSONArray()
        val msgs = ArrayList<ChatMsg>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val role = o.optString("role")
            if (role != "user" && role != "assistant") continue
            msgs.add(ChatMsg("h-$i", role, o.optString("content")))
        }
        Pair(msgs, root.optString("trackerConversationId", ""))
    } catch (_: Exception) {
        Pair(emptyList(), "")
    }
}

private fun persistChat(prefs: Prefs, msgs: List<ChatMsg>, convId: String) {
    try {
        val arr = JSONArray()
        for (m in msgs.takeLast(30)) {
            arr.put(JSONObject().put("role", m.role).put("content", m.content))
        }
        prefs.chatHistoryJson = JSONObject().put("messages", arr).put("trackerConversationId", convId).toString()
    } catch (_: Exception) {
    }
}

private fun authHeaders(prefs: Prefs): Map<String, String> {
    val token = prefs.accountToken.trim()
    return if (token.isNotEmpty()) mapOf("X-Account-Token" to token) else emptyMap()
}

private fun cleanOutput(raw: String): String {
    val s = raw.replace(Regex("(?s) thinking.*?</think>\\s*"), "")
    return s.trim()
}

private suspend fun ensureLocalModel(manager: ModelManager): String? {
    var st = manager.state(ModelManager.QWEN_TEXT)
    if (!st.verified) {
        if (!st.exists) return "Qwen text model is not installed. Open the OCR & Qwen panel below and tap Download & Install."
        val repaired = withContext(Dispatchers.IO) {
            manager.ensureModel(ModelManager.QWEN_TEXT, allowDownloadIfMissing = false)
        }
        if (!repaired.ok) return "Qwen model repair failed: ${repaired.error}"
        st = manager.state(ModelManager.QWEN_TEXT)
        if (!st.verified) return "Qwen model is still not verified."
    }
    val loaded = withContext(Dispatchers.IO) { QwenRuntime.loadIfNeeded(st.file.absolutePath) }
    return if (loaded.ok) null else "Model load failed: ${loaded.error}"
}

@Composable
fun ChatPanel(prefs: Prefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val handler = remember { Handler(Looper.getMainLooper()) }
    val manager = remember { ModelManager(context) }

    val initial = remember { loadChatState(prefs) }
    val messages = remember { mutableStateListOf<ChatMsg>().apply { addAll(initial.first) } }
    var trackerConvId by remember { mutableStateOf(initial.second) }
    var mode by remember { mutableStateOf(if (prefs.chatMode == "tracker") "tracker" else "local") }
    var input by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var cancelFlag = remember { AtomicBoolean(false) }
    var activeTrackerMid by remember { mutableStateOf("") }
    var statusLine by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var depositAddr by remember { mutableStateOf("") }
    var depositAsset by remember { mutableStateOf(1011) }
    var showTopup by remember { mutableStateOf(false) }
    val activeIdx = remember { mutableStateMapOf<String, Int>() }

    fun persist(msgs: List<ChatMsg>, convId: String = trackerConvId) = persistChat(prefs, msgs, convId)

    fun refreshMe() {
        val headers = authHeaders(prefs)
        if (headers.isEmpty()) {
            statusLine = "Not linked — tap Link CoCo account"
            return
        }
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    BatchApi(prefs.serverUrl).rawRequest("GET", "/api/chat/me", null, headers)
                }
                if (!r.ok) {
                    statusLine = if (r.status == 401 || r.status == 403) "Link invalid — link again" else "Tracker HTTP ${r.status}"
                    return@launch
                }
                val credit = r.body.optJSONObject("credit")
                val bal = credit?.optDouble("balance", 0.0) ?: 0.0
                val account = r.body.optJSONObject("account")
                val wallet = account?.optString("wallet_address", "") ?: ""
                val dep = credit?.optJSONObject("deposit")
                depositAddr = dep?.optString("treasury_address", "") ?: ""
                depositAsset = dep?.optInt("asset_id", 1011) ?: 1011
                statusLine = "◈ ${String.format(Locale.US, "%.2f", bal)} BATCH · " +
                    if (wallet.isNotEmpty()) wallet.take(8) + "…" + wallet.takeLast(6) else "linked"
            } catch (e: Exception) {
                statusLine = "Tracker unreachable: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    // initial tracker refresh
    remember { if (mode == "tracker") refreshMe(); 1 }

    fun startLink() {
        error = ""
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            val r = try {
                withContext(Dispatchers.IO) { api.rawRequest("POST", "/api/chat/link/start", JSONObject()) }
            } catch (e: Exception) {
                error = "Link failed: ${e.message ?: e.javaClass.simpleName}"; return@launch
            }
            if (!r.ok) { error = "Link start failed (HTTP ${r.status})"; return@launch }
            val code = r.body.optString("code")
            val secret = r.body.optString("poll_secret")
            val url = r.body.optString("url")
            statusLine = "Approve code $code at $url …"
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
            val approved = withContext(Dispatchers.IO) {
                for (i in 0 until 300) {
                    delay(2000)
                    val pr = try {
                        api.rawRequest("GET", "/api/chat/link/$code?poll_secret=$secret")
                    } catch (_: Exception) { continue }
                    if (!pr.ok) continue
                    val st = pr.body.optString("status")
                    if (st == "approved") return@withContext pr.body
                    if (st == "expired" || st == "consumed") return@withContext null
                }
                null
            }
            if (approved != null) {
                prefs.accountToken = approved.optString("account_token")
                prefs.chatMode = "tracker"
                mode = "tracker"
                val wallet = approved.optString("wallet_address")
                val bal = approved.optDouble("balance", 0.0)
                statusLine = "◈ ${String.format(Locale.US, "%.2f", bal)} BATCH · linked " +
                    wallet.take(8) + "…" + wallet.takeLast(6)
            } else {
                statusLine = "Link expired — tap Link CoCo account again"
            }
        }
    }

    fun updatePending(idx: Int, transform: (ChatMsg) -> ChatMsg) {
        if (idx in messages.indices) messages[idx] = transform(messages[idx])
    }

    fun sendLocal(text: String, idx: Int) {
        cancelFlag.set(false)
        running = true
        error = ""
        scope.launch {
            val loadErr = ensureLocalModel(manager)
            if (loadErr != null) {
                updatePending(idx) { it.copy(content = loadErr, status = "failed", error = loadErr) }
                running = false
                messages.removeAt(idx)
                persist(messages.toList())
                return@launch
            }
            // chat history: system + previous completed messages + new user
            val history = ArrayList<Pair<String, String>>()
            history.add("system" to CHAT_SYSTEM_PROMPT)
            val prior = messages.take(idx).filter { it.status == "done" && it.content.isNotBlank() }.takeLast(10)
            for (m in prior) history.add(m.role to m.content.take(1200))
            history.add("user" to text.take(12000))
            val sb = StringBuilder()
            val result = withContext(Dispatchers.Default) {
                val maxTok = prefs.chatMaxTokens
                QwenRuntime.chat(history, maxTokens = maxTok, temperature = 0.3f, topP = 0.9f, onToken = QwenTokenCallback { delta ->
                    if (cancelFlag.get()) {
                        false
                    } else {
                        sb.append(delta)
                        val snap = sb.toString()
                        handler.post { updatePending(idx) { it.copy(content = snap) } }
                        true
                    }
                })
            }
            if (!result.ok) {
                updatePending(idx) { it.copy(content = "", status = "failed", error = result.error) }
                if (messages.getOrNull(idx)?.content.isNullOrEmpty()) messages[idx] = messages[idx].copy(content = "Local generation failed: ${result.error}")
            } else {
                val out = cleanOutput(result.text).ifBlank { cleanOutput(sb.toString()) }
                val meta = "local · ${result.backend} · ${result.generatedTokens} tok · " +
                    String.format(Locale.US, "%.1f tok/s", result.tokensPerSec) + if (cancelFlag.get()) " · stopped" else ""
                updatePending(idx) { it.copy(content = out, status = "done", meta = meta) }
            }
            running = false
            persist(messages.toList())
        }
    }

    fun sendTracker(text: String, idx: Int) {
        val headers = authHeaders(prefs)
        if (headers.isEmpty()) {
            messages[idx] = messages[idx].copy(content = "Link a CoCo account first (tap Link CoCo account).", status = "failed")
            running = false
            return
        }
        cancelFlag.set(false)
        running = true
        error = ""
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            val body = JSONObject()
                .put("content", text.take(12000))
                .put("max_tokens", prefs.chatMaxTokens)
                .put("temperature", 0.3)
            val path = if (trackerConvId.isBlank()) "/api/chat/turns" else "/api/chat/conversations/$trackerConvId/turns"
            val res = try {
                withContext(Dispatchers.IO) { api.rawRequest("POST", path, body, headers) }
            } catch (e: Exception) {
                updatePending(idx) { it.copy(content = "Tracker unreachable: ${e.message}", status = "failed") }
                running = false
                return@launch
            }
            if (!res.ok) {
                if (res.status == 402) {
                    val need = res.body.optDouble("needed", 0.0)
                    val have = res.body.optDouble("balance", 0.0)
                    val msg = "Insufficient BATCH credit — need ◈ ${String.format(Locale.US, "%.2f", need)}, balance ◈ ${String.format(Locale.US, "%.2f", have)}. Top up BATCH to continue."
                    updatePending(idx) { it.copy(content = msg, status = "failed") }
                    showTopup = true
                } else {
                    val detail = res.body.optString("detail", res.body.optString("error", "HTTP ${res.status}"))
                    updatePending(idx) { it.copy(content = "Tracker error (HTTP ${res.status}): ${detail.take(300)}", status = "failed") }
                }
                running = false
                if (messages.getOrNull(idx)?.status == "failed") {
                    // remove failed placeholder from history prompt list but keep visible? keep visible for clarity
                }
                persist(messages.toList())
                return@launch
            }
            val conv = res.body.optString("conversation_id", trackerConvId)
            if (conv.isNotBlank()) {
                trackerConvId = conv
                persist(messages.toList(), conv)
            }
            val mid = res.body.optJSONObject("assistant_message")?.optString("id") ?: ""
            val price = res.body.optDouble("price_batch", 0.0)
            activeTrackerMid = mid
            updatePending(idx) { it.copy(meta = "pending · ◈ ${String.format(Locale.US, "%.2f", price)} BATCH") }
            var finalBody: JSONObject? = null
            withContext(Dispatchers.IO) {
                for (i in 0 until 200) {
                    if (cancelFlag.get()) {
                        try { api.rawRequest("POST", "/api/chat/turns/$mid/cancel", JSONObject(), headers) } catch (_: Exception) {}
                    }
                    val tr = try {
                        api.rawRequest("GET", "/api/chat/turns/$mid?wait=15", null, headers)
                    } catch (_: Exception) {
                        delay(1500); continue
                    }
                    if (!tr.ok) continue
                    finalBody = tr.body
                    if (tr.body.optString("status", "pending") != "pending") break
                }
            }
            activeTrackerMid = ""
            val fb = finalBody
            if (fb == null) {
                updatePending(idx) { it.copy(content = "Lost connection to tracker while waiting.", status = "failed") }
            } else {
                val st = fb.optString("status", "done")
                val content = fb.optString("content", "")
                val err = fb.optString("error", "")
                val refunded = fb.optBoolean("refunded", false)
                if (st == "done") {
                    val stats = fb.optJSONObject("stats")
                    val meta = "tracker · ${fb.optString("backend", "")} · " +
                        "${stats?.optInt("generated_tokens", 0) ?: 0} tok · " +
                        String.format(Locale.US, "%.1f tok/s", stats?.optDouble("tokens_per_sec", 0.0) ?: 0.0) +
                        " · ◈ ${String.format(Locale.US, "%.2f", price)} BATCH"
                    updatePending(idx) { it.copy(content = content, status = "done", meta = meta) }
                } else if (st == "cancelled") {
                    updatePending(idx) { it.copy(content = "Cancelled — BATCH refunded.", status = "failed") }
                } else {
                    val msg = "Turn failed: ${err.ifBlank { "no worker completed it" }}" + if (refunded) " (BATCH refunded)" else ""
                    updatePending(idx) { it.copy(content = msg, status = "failed") }
                }
            }
            running = false
            persist(messages.toList())
            refreshMe()
        }
    }

    fun send() {
        val text = input.trim()
        if (text.isEmpty() || running) return
        input = ""
        error = ""
        val uid = "u-" + System.nanoTime()
        val aid = "a-" + System.nanoTime()
        messages.add(ChatMsg(uid, "user", text))
        messages.add(ChatMsg(aid, "assistant", "", status = "pending"))
        val idx = messages.size - 1
        activeIdx[aid] = idx
        if (mode == "tracker") sendTracker(text, idx) else sendLocal(text, idx)
    }

    fun stop() {
        if (!running) return
        cancelFlag.set(true)
        val mid = activeTrackerMid
        if (mode == "tracker" && mid.isNotBlank()) {
            val headers = authHeaders(prefs)
            scope.launch(Dispatchers.IO) {
                try { BatchApi(prefs.serverUrl).rawRequest("POST", "/api/chat/turns/$mid/cancel", JSONObject(), headers) } catch (_: Exception) {}
            }
        }
    }

    fun newChat() {
        if (running) return
        messages.clear()
        trackerConvId = ""
        persist(emptyList(), "")
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = ChatCard),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("BatchDaddy Chat", fontWeight = FontWeight.Bold, color = ChatGold, fontSize = 16.sp)
            Text(
                "Chat with Qwen on this device for free, or spend BATCH to send a turn to tracker workers. " +
                    "Ask for work at scale and BatchDaddy drafts a BatchPlan you can validate and deploy.",
                color = ChatDim, fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mode == "local") {
                    Button(onClick = { }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A2F08), contentColor = ChatGold)) {
                        Text("Local Qwen · free", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        prefs.chatMode = "tracker"; mode = "tracker"; error = ""; refreshMe()
                    }, enabled = !running) { Text("BATCH → tracker", fontSize = 12.sp) }
                } else {
                    OutlinedButton(onClick = {
                        prefs.chatMode = "local"; mode = "local"; error = ""
                    }, enabled = !running) { Text("Local Qwen · free", fontSize = 12.sp) }
                    Button(onClick = { }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A2F08), contentColor = ChatGold)) {
                        Text("BATCH → tracker", fontSize = 12.sp)
                    }
                }
            }
            if (mode == "tracker") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { startLink() }, enabled = !running) { Text(if (prefs.accountToken.isBlank()) "Link CoCo account" else "Re-link account", fontSize = 12.sp) }
                    OutlinedButton(onClick = { showTopup = true }, enabled = !running) { Text("Top up", fontSize = 12.sp) }
                    OutlinedButton(onClick = { refreshMe() }, enabled = !running) { Text("Refresh", fontSize = 12.sp) }
                }
                if (statusLine.isNotBlank()) Text(statusLine, color = ChatGold, fontSize = 12.sp)
            }

            if (messages.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (m in messages.takeLast(14)) {
                        ChatMessageCard(m, prefs, onNeedTopup = { showTopup = true }, onBalanceChanged = { refreshMe() })
                    }
                }
                OutlinedButton(onClick = { newChat() }, enabled = !running) { Text("New chat", fontSize = 12.sp) }
            }

            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(if (mode == "tracker") "Message (paid in BATCH per turn)" else "Message local Qwen…", fontSize = 12.sp) },
                enabled = !running,
                maxLines = 4,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { send() }, enabled = !running && input.isNotBlank()) { Text("Send") }
                if (running) OutlinedButton(onClick = { stop() }) { Text("Stop", color = ChatRed) }
            }
            if (error.isNotBlank()) Text(error, color = ChatRed, fontSize = 12.sp)
            Text(
                "Chat local or BATCH-paid tracker turns — no rate limits; plans never deploy without your tap. v$CHAT_SPEC_VERSION",
                color = ChatDim, fontSize = 10.sp,
            )
        }
    }

    if (showTopup) {
        AlertDialog(
            onDismissRequest = { showTopup = false },
            title = { Text("Top up with BATCH") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Send BATCH on CoCo Mainnet (asset #$depositAsset) to the BatchDaddy treasury from your linked BATCH wallet. " +
                            "Your chat balance updates automatically after finality. No rate limits — usage is paid from this balance.",
                        fontSize = 12.sp,
                    )
                    Text(
                        depositAddr.ifBlank { "Treasury address not loaded yet — tap Refresh while linked." },
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    )
                    Text(statusLine, color = ChatGold, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (depositAddr.isNotBlank()) {
                        try {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("BatchDaddy treasury", depositAddr))
                        } catch (_: Exception) {}
                    }
                    showTopup = false
                }) { Text("Copy address") }
            },
            dismissButton = { TextButton(onClick = { showTopup = false }) { Text("Close") } },
        )
    }
}

@Composable
private fun ChatMessageCard(m: ChatMsg, prefs: Prefs, onNeedTopup: () -> Unit, onBalanceChanged: () -> Unit) {
    val isUser = m.role == "user"
    Card(colors = CardDefaults.cardColors(containerColor = if (isUser) Color(0xFF1C2330) else Color(0xFF0D1117))) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (isUser) "You" else "BatchDaddy", color = if (isUser) ChatBlue else ChatGold, fontWeight = FontWeight.Bold, fontSize = 11.sp)
            if (isUser) {
                SelectionContainer { Text(m.content, fontSize = 13.sp) }
            } else {
                if (m.status == "pending" && m.content.isBlank()) {
                    Text(m.meta.ifBlank { "Thinking…" }, color = ChatDim, fontSize = 12.sp)
                } else {
                    val segments = splitPlans(m.content)
                    var planIndex = 0
                    for (seg in segments) {
                        if (seg.isPlan && seg.plan != null) {
                            PlanCardView(seg.plan, key = "${m.id}:${planIndex++}", prefs = prefs, onNeedTopup = onNeedTopup, onBalanceChanged = onBalanceChanged)
                        } else if (seg.text.isNotBlank()) {
                            SelectionContainer { Text(seg.text, fontSize = 13.sp) }
                        }
                    }
                }
                if (m.meta.isNotBlank()) Text(m.meta, color = ChatDim, fontSize = 10.sp)
                if (m.status == "failed" && m.error.isNotBlank() && !m.content.contains(m.error)) {
                    Text(m.error, color = ChatRed, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun PlanCardView(plan: JSONObject, key: String, prefs: Prefs, onNeedTopup: () -> Unit, onBalanceChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    val inputs = plan.optJSONArray("inputs") ?: JSONArray()
    val stages = plan.optJSONArray("stages") ?: JSONArray()
    val inputText = remember(key) { mutableStateMapOf<String, String>() }
    var busy by remember(key) { mutableStateOf(false) }
    var resultText by remember(key) { mutableStateOf("") }
    var errorText by remember(key) { mutableStateOf("") }
    var deployedProject by remember(key) { mutableStateOf<JSONObject?>(null) }

    fun buildBody(): JSONObject {
        val inputValues = JSONObject()
        for (i in 0 until inputs.length()) {
            val inp = inputs.optJSONObject(i) ?: continue
            val id = inp.optString("id")
            val kind = inp.optString("kind", "items")
            if (kind == "files") continue
            val lines = (inputText[id] ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isNotEmpty()) inputValues.put(id, JSONArray(lines))
        }
        return JSONObject().put("plan", plan).put("input_values", inputValues).put("uploads", JSONObject())
    }

    fun validateThenDeploy(deploy: Boolean) {
        val headers = authHeaders(prefs)
        if (headers.isEmpty()) { errorText = "Link a CoCo account first (BATCH mode → Link CoCo account)."; return }
        busy = true; errorText = ""; resultText = ""
        scope.launch {
            val api = BatchApi(prefs.serverUrl)
            val body = buildBody()
            try {
                val vr = withContext(Dispatchers.IO) { api.rawRequest("POST", "/api/plans/validate", body, headers) }
                if (!vr.ok) { errorText = "Validate failed (HTTP ${vr.status})"; busy = false; return@launch }
                val est = vr.body.optJSONObject("estimate")
                if (!vr.body.optBoolean("ok", false)) {
                    val errs = vr.body.optJSONArray("errors")
                    val list = ArrayList<String>()
                    if (errs != null) for (i in 0 until errs.length()) list.add(errs.optString(i))
                    errorText = list.joinToString("\n").ifBlank { "Plan is not valid yet — add required inputs." }
                    busy = false; return@launch
                }
                val total = est?.optDouble("total_batch", 0.0) ?: 0.0
                val needs = vr.body.optJSONArray("needs_inputs")
                val needsLabels = ArrayList<String>()
                if (needs != null) for (i in 0 until needs.length()) needsLabels.add(needs.optJSONObject(i)?.optString("label", "input") ?: "input")
                resultText = "Estimated cost: ◈ ${String.format(Locale.US, "%.2f", total)} BATCH" +
                    if (needsLabels.isNotEmpty()) " · needs: ${needsLabels.joinToString(", ")}" else ""
                if (!deploy) { busy = false; return@launch }
                if (!needsLabels.isEmpty()) { errorText = "Provide the required inputs above first."; busy = false; return@launch }
                val pr = withContext(Dispatchers.IO) { api.rawRequest("POST", "/api/projects", body, headers) }
                if (!pr.ok) {
                    if (pr.status == 402) {
                        val need = pr.body.optDouble("needed", 0.0)
                        val have = pr.body.optDouble("balance", 0.0)
                        errorText = "Insufficient BATCH credit — need ◈ ${String.format(Locale.US, "%.2f", need)}, balance ◈ ${String.format(Locale.US, "%.2f", have)}."
                        onNeedTopup()
                    } else {
                        errorText = "Deploy failed (HTTP ${pr.status}): " + pr.body.optString("detail", pr.body.optString("error", "")).take(300)
                    }
                } else {
                    deployedProject = pr.body
                    onBalanceChanged()
                }
            } catch (e: Exception) {
                errorText = "Request failed: ${e.message ?: e.javaClass.simpleName}"
            }
            busy = false
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B1A12))) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("⚡ ${plan.optString("title", "BatchPlan")}", color = ChatGold, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            val summary = plan.optString("summary", "")
            if (summary.isNotBlank()) Text(summary, color = ChatDim, fontSize = 12.sp)
            for (i in 0 until stages.length()) {
                val s = stages.optJSONObject(i) ?: continue
                val src = when {
                    s.has("input_ref") -> "input: ${s.optString("input_ref")}"
                    s.has("inputs_from") -> "from ${s.optJSONObject("inputs_from")?.optString("stage")} · ${s.optJSONObject("inputs_from")?.optString("wiring")}"
                    else -> ""
                }
                Text(
                    "${i + 1}. ${s.optString("name", s.optString("id"))} [${s.optString("job_type")}] $src\n${s.optString("instructions", "").take(400)}",
                    color = Color(0xFFC9D1D9), fontSize = 11.sp,
                )
            }
            for (i in 0 until inputs.length()) {
                val inp = inputs.optJSONObject(i) ?: continue
                val id = inp.optString("id")
                val label = inp.optString("label", id)
                if (inp.optString("kind") == "files") {
                    Text("$label — files input: upload from batch.cocoio.cc/chat or Desktop (not available on Android v1).", color = ChatDim, fontSize = 11.sp)
                } else {
                    OutlinedTextField(
                        value = inputText[id] ?: "",
                        onValueChange = { inputText[id] = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("$label — one item per line", fontSize = 11.sp) },
                        enabled = !busy,
                        maxLines = 4,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { validateThenDeploy(false) }, enabled = !busy) { Text("Validate & estimate", fontSize = 11.sp) }
                Button(onClick = { validateThenDeploy(true) }, enabled = !busy, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB))) {
                    Text("Deploy", fontSize = 11.sp)
                }
            }
            if (resultText.isNotBlank()) Text(resultText, color = ChatGold, fontSize = 11.sp)
            if (errorText.isNotBlank()) Text(errorText, color = ChatRed, fontSize = 11.sp)
            deployedProject?.let { p ->
                val status = p.optString("status", "")
                val color = when (status) { "complete" -> ChatGreen; "failed" -> ChatRed; "partial" -> ChatGold; else -> ChatBlue }
                Text("📦 Project ${p.optString("id")} · ◈ ${String.format(Locale.US, "%.2f", p.optDouble("price_batch", 0.0))} BATCH", color = Color(0xFFE6EDF3), fontSize = 12.sp)
                Text("status: $status" + if (p.optString("error", "").isNotBlank()) " — ${p.optString("error")}" else "", color = color, fontSize = 12.sp)
                val stArr = p.optJSONArray("stages")
                if (stArr != null) {
                    for (i in 0 until stArr.length()) {
                        val st = stArr.optJSONObject(i) ?: continue
                        Text("• ${st.optString("name", st.optString("stage_id"))}: ${st.optString("status")} (${st.optInt("done", 0)}✓${if (st.optInt("failed", 0) > 0) " ${st.optInt("failed", 0)}✗" else ""})", color = ChatDim, fontSize = 11.sp)
                    }
                }
                val outs = p.optJSONArray("outputs")
                if (outs != null && outs.length() > 0) {
                    val sb = StringBuilder()
                    for (i in 0 until minOf(outs.length(), 4)) {
                        if (sb.isNotEmpty()) sb.append("\n---\n")
                        sb.append(outs.optString(i).take(600))
                    }
                    SelectionContainer { Text(sb.toString(), fontSize = 11.sp, color = Color(0xFFC9D1D9)) }
                }
                Text("Track live status at batch.cocoio.cc/chat", color = ChatDim, fontSize = 10.sp)
            }
        }
    }
}
