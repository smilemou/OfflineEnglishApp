package com.example.offlineenglishapp

import android.graphics.BitmapFactory
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.room.Room
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS &&
                (tts?.setLanguage(Locale.US) ?: -1) >= TextToSpeech.LANG_AVAILABLE
        }
        val questions = loadQuestions(this)
        val dao = Room.databaseBuilder(applicationContext, AppDb::class.java, "study.db")
            .build().dao()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { QuizScreen(questions, dao) }
            }
        }
    }

    private fun speak(text: String, rate: Float) {
        val engine = tts
        if (engine == null || !ttsReady) {
            Toast.makeText(this, "請先安裝英文離線語音（設定 > 文字轉語音）", Toast.LENGTH_LONG).show()
            return
        }
        engine.stop()
        engine.setSpeechRate(rate)
        // 依說話者與選項分段，男女聲用不同音調
        text.split(Regex("(?=Man:|Woman:|\\([A-D]\\))"))
            .filter { it.isNotBlank() }
            .forEachIndexed { i, part ->
                engine.setPitch(if (part.startsWith("Man:")) 0.8f else if (part.startsWith("Woman:")) 1.2f else 1f)
                val line = part.removePrefix("Man:").removePrefix("Woman:")
                engine.speak(line, TextToSpeech.QUEUE_ADD, null, "u$i")
                engine.playSilentUtterance(400, TextToSpeech.QUEUE_ADD, "s$i")
            }
    }

    override fun onStop() {
        tts?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun QuizScreen(all: List<Question>, dao: AnswerDao) {
        val answers by remember { dao.all() }.collectAsState(emptyList())
        val scope = rememberCoroutineScope()
        var label by remember { mutableStateOf("全部") }
        var list by remember { mutableStateOf(all) }
        var index by remember { mutableStateOf(0) }
        var chosen by remember { mutableStateOf<Int?>(null) }
        var slow by remember { mutableStateOf(false) }

        fun go(i: Int) { tts?.stop(); index = i; chosen = null }
        fun filter(name: String, items: List<Question>) { label = name; list = items; go(0) }

        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(label == "全部", { filter("全部", all) }, { Text("全部") })
                (1..7).forEach { p ->
                    FilterChip(label == "P$p", { filter("P$p", all.filter { it.part == p }) }, { Text("Part $p") })
                }
                FilterChip(label == "錯題", {
                    val wrong = answers.filter { !it.correct }.map { it.questionId }.toSet()
                    filter("錯題", all.filter { it.id in wrong })
                }, { Text("錯題本") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("已作答 ${answers.size}・答對 ${answers.count { it.correct }}", Modifier.weight(1f))
                Text("清除紀錄", Modifier.clickable { scope.launch { dao.clear() } },
                    color = MaterialTheme.colorScheme.primary)
            }

            val q = list.getOrNull(index)
            if (q == null) {
                Text("目前沒有題目")
                return@Column
            }
            key(q.id) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Part ${q.part}（${index + 1}/${list.size}）", style = MaterialTheme.typography.titleMedium)
                    q.image?.let { AssetImage(it) }
                    if (q.isListening) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({ speak(q.context, if (slow) 0.75f else 1f) }) { Text("▶ 播放") }
                            FilterChip(slow, { slow = !slow }, { Text("慢速") })
                        }
                    }
                    // 聽力題作答後才顯示逐字稿
                    if (!q.isListening || chosen != null) Text(q.context)
                    Text(q.question, style = MaterialTheme.typography.titleMedium)
                    q.options.forEachIndexed { i, option ->
                        val mark = when {
                            chosen == null -> ""
                            i == q.correct -> "✅ "
                            i == chosen -> "❌ "
                            else -> ""
                        }
                        OutlinedButton({
                            if (chosen == null) {
                                chosen = i
                                scope.launch { dao.save(Answer(q.id, i == q.correct)) }
                            }
                        }, Modifier.fillMaxWidth()) { Text(mark + option) }
                    }
                    if (chosen != null) Text(q.explanation)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Button({ go(index - 1) }, enabled = index > 0) { Text("上一題") }
                Button({ go(index + 1) }, enabled = index < list.lastIndex) { Text("下一題") }
            }
        }
    }

    @Composable
    private fun AssetImage(name: String) {
        val context = LocalContext.current
        val bitmap = remember(name) {
            runCatching { context.assets.open(name).use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth())
        else Text("（缺少圖片：請將 $name 放入 app/src/main/assets）")
    }
}
