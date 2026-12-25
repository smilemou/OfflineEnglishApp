// ============================================================================
// Android 離線英文學習與新制多益模擬考 APP (Kotlin + Jetpack Compose + Room + Media3)
// 檔案：MainActivity.kt (完整單檔架構示範，可直接貼入 Android Studio 專案編譯)
// ============================================================================

package com.example.offlineenglishapp

import android.content.Context
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.room.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.max
import kotlin.math.roundToInt

// ============================================================================
// 1. 資料庫實體 (Room Entities) - 支援完全離線儲存
// ============================================================================

@Entity(tableName = "courses")
data class CourseEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val title: String,
    val audioFilePath: String, // 複製到 App 私有目錄的 MP3 路徑
    val transcript: String,    // 逐字稿（可透過離線語音辨識 Vosk/Whisper.cpp 或 SRT 匯入）
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "vocabularies")
data class VocabularyEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val courseId: Int,
    val word: String,
    val englishDefinition: String, // 單字英文說明
    val exampleSentence: String,   // 英文例句
    // 遺忘曲線 (SM-2 演算法參數)
    val repetitions: Int = 0,
    val intervalDays: Int = 1,
    val easeFactor: Float = 2.5f,
    val nextReviewTime: Long = System.currentTimeMillis()
)

@Entity(tableName = "toeic_records")
data class ToeicRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val dateTimestamp: Long = System.currentTimeMillis(),
    val mode: String,          // "完整模擬考 (200題/120分)" 或 "迷你測驗 (20題/12分)"
    val listeningScore: Int,   // 聽力分數 (5 - 495)
    val readingScore: Int,     // 閱讀分數 (5 - 495)
    val totalScore: Int,       // 總分 (10 - 990)
    val durationSeconds: Int
)

// ============================================================================
// 2. 資料存取物件 (DAO) 與 Room Database
// ============================================================================

@Dao
interface LearningDao {
    @Query("SELECT * FROM courses ORDER BY createdAt DESC")
    fun getAllCourses(): Flow<List<CourseEntity>>

    @Insert
    suspend fun insertCourse(course: CourseEntity): Long

    @Query("SELECT * FROM vocabularies WHERE courseId = :courseId")
    fun getVocabByCourse(courseId: Int): Flow<List<VocabularyEntity>>

    @Query("SELECT * FROM vocabularies WHERE nextReviewTime <= :currentTime ORDER BY nextReviewTime ASC")
    fun getDueVocabularies(currentTime: Long): Flow<List<VocabularyEntity>>

    @Insert
    suspend fun insertVocabularies(vocabs: List<VocabularyEntity>)

    @Update
    suspend fun updateVocabulary(vocab: VocabularyEntity)

    @Query("SELECT * FROM toeic_records ORDER BY dateTimestamp DESC")
    fun getAllToeicRecords(): Flow<List<ToeicRecordEntity>>

    @Insert
    suspend fun insertToeicRecord(record: ToeicRecordEntity)
}

@Database(
    entities = [CourseEntity::class, VocabularyEntity::class, ToeicRecordEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun learningDao(): LearningDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null
        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "offline_english_db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

// ============================================================================
// 3. 核心演算法：遺忘曲線 (SM-2) 與 離線課程生成器
// ============================================================================

object SpacedRepetitionEngine {
    /**
     * 根據用戶對單字的熟悉度評分 (0~5) 計算下次複習時間
     * quality: 5=秒答, 4=想一下答對, 3=勉強答對, 2=忘記但有印象, 1=完全忘記
     */
    fun calculateNextReview(vocab: VocabularyEntity, quality: Int): VocabularyEntity {
        val q = quality.coerceIn(0, 5)
        var reps = vocab.repetitions
        var interval = vocab.intervalDays
        var ef = vocab.easeFactor

        if (q >= 3) {
            interval = when (reps) {
                0 -> 1
                1 -> 6
                else -> (interval * ef).roundToInt()
            }
            reps += 1
        } else {
            reps = 0
            interval = 1
        }

        ef = max(1.3f, ef + (0.1f - (5 - q) * (0.08f + (5 - q) * 0.02f)))
        val nextTime = System.currentTimeMillis() + interval * 24L * 60L * 60L * 1000L

        return vocab.copy(
            repetitions = reps,
            intervalDays = interval,
            easeFactor = ef,
            nextReviewTime = nextTime
        )
    }
}

object OfflineCourseGenerator {
    // 內建離線精簡英英字典 (實務上可打包 SQLite 離線字典檔如 WordNet 或 ECDICT)
    private val offlineDictionary = mapOf(
        "quarterly" to Pair(
            "Happening or produced once every three months.",
            "The company releases its quarterly financial report every April."
        ),
        "revenue" to Pair(
            "Income generated from normal business operations and other sources.",
            "Advertising revenue increased by 15 percent this year."
        ),
        "allocate" to Pair(
            "To distribute resources or duties for a particular purpose.",
            "Management decided to allocate more budget to research and development."
        ),
        "itinerary" to Pair(
            "A planned route or journey, including times and places to visit.",
            "Please review the attached travel itinerary before your flight."
        ),
        "compliant" to Pair(
            "Meeting or in accordance with rules, standards, or regulations.",
            "All new software systems must be fully compliant with security policies."
        )
    )

    fun copyUriToInternalStorage(context: Context, uri: Uri, fileName: String): String {
        val dir = File(context.filesDir, "imported_mp3")
        if (!dir.exists()) dir.mkdirs()
        val destFile = File(dir, "${System.currentTimeMillis()}_$fileName")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        }
        return destFile.absolutePath
    }

    /**
     * 根據匯入的 MP3 與逐字稿（可搭配離線 Vosk / Whisper.cpp 產生）建立學習單元
     */
    fun extractVocabularies(courseId: Int, transcript: String): List<VocabularyEntity> {
        val words = transcript.lowercase()
            .replace(Regex("[^a-z\s]"), "")
            .split(Regex("\s+"))
            .distinct()

        val result = mutableListOf<VocabularyEntity>()
        for (w in words) {
            offlineDictionary[w]?.let { (def, ex) ->
                result.add(
                    VocabularyEntity(
                        courseId = courseId,
                        word = w,
                        englishDefinition = def,
                        exampleSentence = ex
                    )
                )
            }
        }
        // 若逐字稿無匹配內建字典，提供預設商務單字以確保功能可測試
        if (result.isEmpty()) {
            offlineDictionary.forEach { (w, pair) ->
                result.add(
                    VocabularyEntity(
                        courseId = courseId,
                        word = w,
                        englishDefinition = pair.first,
                        exampleSentence = pair.second
                    )
                )
            }
        }
        return result
    }

    /**
     * 產生克漏字題目：將逐字稿中的關鍵單字挖空
     */
    fun generateClozeTest(transcript: String, targetWords: List<String>): Pair<String, List<String>> {
        var clozeText = transcript
        val answers = mutableListOf<String>()
        targetWords.take(5).forEachIndexed { index, word ->
            val regex = Regex("\b$word\b", RegexOption.IGNORE_CASE)
            if (regex.containsMatchIn(clozeText)) {
                clozeText = regex.replaceFirst(clozeText, " [ (${index + 1}) ______ ] ")
                answers.add(word)
            }
        }
        return Pair(clozeText, answers)
    }
}

// ============================================================================
// 4. 新制多益 (New TOEIC) 離線模擬考題庫與計分器
// ============================================================================

data class ToeicQuestion(
    val id: Int,
    val part: Int,             // Part 1~4 (聽力), Part 5~7 (閱讀)
    val isListening: Boolean,
    val contextText: String,   // 題幹或文章/對話腳本 (離線時可由 TTS 朗讀聽力題)
    val question: String,
    val options: List<String>, // A, B, C, D
    val correctIndex: Int
)

object OfflineToeicBank {
    // 範例題庫 (正式版可從 assets/toeic_bank.db 讀取數千題離線題庫)
    val sampleQuestions = listOf(
        ToeicQuestion(
            id = 1, part = 2, isListening = true,
            contextText = "Audio Script: Where should I store the extra printer cartridges?",
            question = "Listen to the question and choose the best response.",
            options = listOf(
                "(A) Yes, the printer is working fine.",
                "(B) Put them in the supply cabinet on the second floor.",
                "(C) About twenty pages per minute."
            ),
            correctIndex = 1
        ),
        ToeicQuestion(
            id = 2, part = 3, isListening = true,
            contextText = "Conversation: W: Did you finalize the quarterly budget? M: Almost, I just need approval from the finance director before allocating the funds.",
            question = "What is the man waiting for?",
            options = listOf(
                "(A) A flight itinerary",
                "(B) Approval from the finance director",
                "(C) New office equipment",
                "(D) A client refund"
            ),
            correctIndex = 1
        ),
        ToeicQuestion(
            id = 3, part = 5, isListening = false,
            contextText = "Incomplete Sentences",
            question = "All employees must ensure their workstations are _______ with the updated information security guidelines.",
            options = listOf("(A) comply", "(B) compliance", "(C) compliant", "(D) complied"),
            correctIndex = 2
        ),
        ToeicQuestion(
            id = 4, part = 6, isListening = false,
            contextText = "Memo: Due to scheduled server maintenance this Saturday, access to the internal portal will be temporarily unavailable. _______, all urgent files should be downloaded by Friday afternoon.",
            question = "Select the best transition word for the blank.",
            options = listOf("(A) Therefore", "(B) However", "(C) Although", "(D) Meanwhile"),
            correctIndex = 0
        ),
        ToeicQuestion(
            id = 5, part = 7, isListening = false,
            contextText = "Notice: GreenTech Corp announced a 12% increase in quarterly revenue, driven largely by strong demand for its solar storage units in Asia.",
            question = "What contributed most to GreenTech Corp's revenue growth?",
            options = listOf(
                "(A) Reduced manufacturing costs",
                "(B) Demand for solar storage units",
                "(C) A merger with a European firm",
                "(D) Government tax subsidies"
            ),
            correctIndex = 1
        )
    )

    /**
     * 新制多益量尺分數換算 (5 ~ 495 分)
     */
    fun calculateScaledScore(correctCount: Int, totalCount: Int): Int {
        if (totalCount == 0) return 5
        val ratio = correctCount.toFloat() / totalCount.toFloat()
        val rawScaled = (5 + ratio * 490).roundToInt()
        // 多益分數以 5 分為一個級距
        return ((rawScaled + 2) / 5 * 5).coerceIn(5, 495)
    }
}

// ============================================================================
// 5. Jetpack Compose UI 介面與互動邏輯
// ============================================================================

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = AppDatabase.getDatabase(this)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                OfflineEnglishApp(db.learningDao())
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineEnglishApp(dao: LearningDao) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val dueVocabs by dao.getDueVocabularies(System.currentTimeMillis()).collectAsState(initial = emptyList())

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("離線英文與多益特訓", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.LibraryMusic, contentDescription = null) },
                    label = { Text("MP3課程") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Quiz, contentDescription = null) },
                    label = { Text("多益模考") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = {
                        BadgedBox(badge = {
                            if (dueVocabs.isNotEmpty()) Badge { Text("${dueVocabs.size}") }
                        }) {
                            Icon(Icons.Default.History, contentDescription = null)
                        }
                    },
                    label = { Text("遺忘曲線複習") }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            when (selectedTab) {
                0 -> Mp3CourseScreen(dao)
                1 -> ToeicExamScreen(dao)
                2 -> SpacedReviewScreen(dao, dueVocabs)
            }
        }
    }
}

// ----------------------------------------------------------------------------
// 分頁 1：MP3 匯入與三合一學習單元 (跟讀 / 克漏字 / 單字英英解釋與例句)
// ----------------------------------------------------------------------------
@Composable
fun Mp3CourseScreen(dao: LearningDao) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val courses by dao.getAllCourses().collectAsState(initial = emptyList())
    var selectedCourse by remember { mutableStateOf<CourseEntity?>(null) }

    var showImportDialog by remember { mutableStateOf(false) }
    var importedUri by remember { mutableStateOf<Uri?>(null) }
    var courseTitle by remember { mutableStateOf("") }
    var transcriptInput by remember {
        mutableStateOf("Our quarterly revenue increased because we allocate resources to compliant systems according to the itinerary.")
    }

    val mp3Picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            importedUri = uri
            courseTitle = "MP3 課程 ${courses.size + 1}"
            showImportDialog = true
        }
    }

    if (selectedCourse != null) {
        CourseDetailStudyView(
            course = selectedCourse!!,
            dao = dao,
            onBack = { selectedCourse = null }
        )
        return
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Button(
            onClick = { mp3Picker.launch("audio/mpeg") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(Icons.Default.UploadFile, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("匯入本機 MP3 音檔產生離線課程")
        }

        Spacer(Modifier.height(16.dp))
        Text("已建立的離線課程 (${courses.size})", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(courses) { course ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { selectedCourse = course },
                    elevation = CardDefaults.cardElevation(2.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(course.title, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(
                            text = course.transcript,
                            maxLines = 2,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray
                        )
                    }
                }
            }
        }
    }

    if (showImportDialog && importedUri != null) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("設定課程與逐字稿") },
            text = {
                Column {
                    OutlinedTextField(
                        value = courseTitle,
                        onValueChange = { courseTitle = it },
                        label = { Text("課程名稱") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = transcriptInput,
                        onValueChange = { transcriptInput = it },
                        label = { Text("音檔逐字稿 (支援離線語音辨識自動填入)") },
                        modifier = Modifier.fillMaxWidth().height(120.dp)
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        val savedPath = OfflineCourseGenerator.copyUriToInternalStorage(
                            context, importedUri!!, "lesson.mp3"
                        )
                        val newId = dao.insertCourse(
                            CourseEntity(
                                title = courseTitle,
                                audioFilePath = savedPath,
                                transcript = transcriptInput
                            )
                        ).toInt()
                        val vocabs = OfflineCourseGenerator.extractVocabularies(newId, transcriptInput)
                        dao.insertVocabularies(vocabs)
                        showImportDialog = false
                    }
                }) { Text("生成課程") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
fun CourseDetailStudyView(course: CourseEntity, dao: LearningDao, onBack: () -> Unit) {
    val context = LocalContext.current
    val vocabs by dao.getVocabByCourse(course.id).collectAsState(initial = emptyList())
    var unitTab by remember { mutableIntStateOf(0) } // 0: 跟讀, 1: 克漏字, 2: 單字英解

    // 播放器狀態
    val mediaPlayer = remember { MediaPlayer() }
    var isPlaying by remember { mutableStateOf(false) }

    // 錄音跟讀狀態
    var isRecording by remember { mutableStateOf(false) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    val userRecordFile = remember { File(context.cacheDir, "shadowing_temp.3gp") }

    DisposableEffect(course.id) {
        try {
            mediaPlayer.setDataSource(course.audioFilePath)
            mediaPlayer.prepare()
            mediaPlayer.setOnCompletionListener { isPlaying = false }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        onDispose {
            mediaPlayer.release()
            recorder?.release()
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = null) }
            Text(course.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        TabRow(selectedTabIndex = unitTab) {
            Tab(selected = unitTab == 0, onClick = { unitTab = 0 }, text = { Text("1. 跟讀單元") })
            Tab(selected = unitTab == 1, onClick = { unitTab = 1 }, text = { Text("2. 克漏字單元") })
            Tab(selected = unitTab == 2, onClick = { unitTab = 2 }, text = { Text("3. 單字英解") })
        }

        Spacer(Modifier.height(16.dp))

        when (unitTab) {
            0 -> {
                // 跟讀單元：原音播放 + 錄音比對
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("原文逐字稿：", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(course.transcript, fontSize = 16.sp, lineHeight = 24.sp)
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = {
                                if (isPlaying) {
                                    mediaPlayer.pause()
                                    isPlaying = false
                                } else {
                                    mediaPlayer.start()
                                    isPlaying = true
                                }
                            }) {
                                Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null)
                                Text(if (isPlaying) "暫停原音" else "播放原音")
                            }

                            OutlinedButton(onClick = {
                                if (!isRecording) {
                                    recorder = MediaRecorder().apply {
                                        setAudioSource(MediaRecorder.AudioSource.MIC)
                                        setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                                        setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                                        setOutputFile(userRecordFile.absolutePath)
                                        prepare()
                                        start()
                                    }
                                    isRecording = true
                                } else {
                                    recorder?.stop()
                                    recorder?.release()
                                    recorder = null
                                    isRecording = false
                                    // 播放剛錄製的跟讀聲音
                                    MediaPlayer().apply {
                                        setDataSource(userRecordFile.absolutePath)
                                        prepare()
                                        start()
                                    }
                                }
                            }) {
                                Icon(Icons.Default.Mic, null, tint = if (isRecording) Color.Red else Color.Unspecified)
                                Text(if (isRecording) "停止並回放跟讀" else "開始跟讀錄音")
                            }
                        }
                    }
                }
            }
            1 -> {
                // 克漏字單元
                val (clozeText, answers) = remember(course, vocabs) {
                    OfflineCourseGenerator.generateClozeTest(course.transcript, vocabs.map { it.word })
                }
                var userInputs by remember { mutableStateOf(List(answers.size) { "" }) }
                var checked by remember { mutableStateOf(false) }

                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(clozeText, modifier = Modifier.padding(16.dp), fontSize = 16.sp, lineHeight = 26.sp)
                        }
                    }
                    items(answers.size) { idx ->
                        val isCorrect = userInputs[idx].trim().equals(answers[idx], ignoreCase = true)
                        OutlinedTextField(
                            value = userInputs[idx],
                            onValueChange = { text ->
                                userInputs = userInputs.toMutableList().also { it[idx] = text }
                                checked = false
                            },
                            label = { Text("空格 (${idx + 1}) 答案") },
                            trailingIcon = {
                                if (checked) {
                                    Text(
                                        if (isCorrect) "✓ 正確" else "✗ (${answers[idx]})",
                                        color = if (isCorrect) Color(0xFF2E7D32) else Color.Red,
                                        modifier = Modifier.padding(end = 8.dp)
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        Button(onClick = { checked = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("批改克漏字")
                        }
                    }
                }
            }
            2 -> {
                // 單字英文說明含例句
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(vocabs) { v ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(v.word, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.height(4.dp))
                                Text("Definition: ${v.englishDefinition}", fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(4.dp))
                                Text("Example: "${v.exampleSentence}"", style = MaterialTheme.typography.bodyMedium, color = Color.DarkGray)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ----------------------------------------------------------------------------
// 分頁 2：獨立新制多益 (New TOEIC) 模擬考與歷次成績紀錄
// ----------------------------------------------------------------------------
@Composable
fun ToeicExamScreen(dao: LearningDao) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val records by dao.getAllToeicRecords().collectAsState(initial = emptyList())

    var isExamActive by remember { mutableStateOf(false) }
    var examModeTitle by remember { mutableStateOf("") }
    var totalSeconds by remember { mutableIntStateOf(0) }
    var remainingSeconds by remember { mutableIntStateOf(0) }
    var currentIndex by remember { mutableIntStateOf(0) }
    val userAnswers = remember { mutableStateMapOf<Int, Int>() }

    // 離線 TTS 朗讀聽力題
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        val engine = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
            }
        }
        tts = engine
        onDispose { engine.shutdown() }
    }

    // 考試倒數計時器
    LaunchedEffect(isExamActive) {
        while (isExamActive && remainingSeconds > 0) {
            delay(1000L)
            remainingSeconds -= 1
        }
        if (isExamActive && remainingSeconds == 0) {
            // 時間到自動交卷
            isExamActive = false
        }
    }

    if (isExamActive) {
        val questions = OfflineToeicBank.sampleQuestions
        val q = questions[currentIndex]
        val mins = remainingSeconds / 60
        val secs = remainingSeconds % 60

        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Part ${q.part} | 第 ${currentIndex + 1}/${questions.size} 題", fontWeight = FontWeight.Bold)
                Text(
                    text = String.format("剩餘時間 %02d:%02d", mins, secs),
                    color = if (remainingSeconds < 60) Color.Red else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    if (q.isListening) {
                        Button(onClick = {
                            tts?.speak(q.contextText.removePrefix("Audio Script: "), TextToSpeech.QUEUE_FLUSH, null, null)
                        }) {
                            Icon(Icons.Default.VolumeUp, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("播放離線聽力音檔")
                        }
                    } else {
                        Text(q.contextText, fontSize = 15.sp, lineHeight = 22.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(q.question, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }

            Spacer(Modifier.height(12.dp))
            q.options.forEachIndexed { idx, opt ->
                val selected = userAnswers[q.id] == idx
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer else Color(0xFFF5F5F5),
                            RoundedCornerShape(8.dp)
                        )
                        .clickable { userAnswers[q.id] = idx }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selected, onClick = { userAnswers[q.id] = idx })
                    Text(opt)
                }
            }

            Spacer(Modifier.weight(1f))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                OutlinedButton(
                    enabled = currentIndex > 0,
                    onClick = { currentIndex -= 1 }
                ) { Text("上一題") }

                if (currentIndex < questions.size - 1) {
                    Button(onClick = { currentIndex += 1 }) { Text("下一題") }
                } else {
                    Button(onClick = {
                        // 計算聽力與閱讀量尺分數並存入 SQLite
                        val lQuestions = questions.filter { it.isListening }
                        val rQuestions = questions.filter { !it.isListening }
                        val lCorrect = lQuestions.count { userAnswers[it.id] == it.correctIndex }
                        val rCorrect = rQuestions.count { userAnswers[it.id] == it.correctIndex }

                        val lScore = OfflineToeicBank.calculateScaledScore(lCorrect, lQuestions.size)
                        val rScore = OfflineToeicBank.calculateScaledScore(rCorrect, rQuestions.size)

                        scope.launch {
                            dao.insertToeicRecord(
                                ToeicRecordEntity(
                                    mode = examModeTitle,
                                    listeningScore = lScore,
                                    readingScore = rScore,
                                    totalScore = lScore + rScore,
                                    durationSeconds = totalSeconds - remainingSeconds
                                )
                            )
                            isExamActive = false
                        }
                    }) { Text("交卷並計算多益成績") }
                }
            }
        }
        return
    }

    // 模擬考大廳與歷次成績紀錄
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("新制多益 (New TOEIC) 離線模擬考", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("涵蓋 Part 1-4 聽力 (45分/100題) 與 Part 5-7 閱讀 (75分/100題)", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                modifier = Modifier.weight(1f),
                onClick = {
                    examModeTitle = "全真模擬考 (120分鐘/200題規範)"
                    totalSeconds = 120 * 60
                    remainingSeconds = totalSeconds
                    currentIndex = 0
                    userAnswers.clear()
                    isExamActive = true
                }
            ) { Text("全真模擬 (120分)") }

            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    examModeTitle = "快速實戰測驗 (15分鐘)"
                    totalSeconds = 15 * 60
                    remainingSeconds = totalSeconds
                    currentIndex = 0
                    userAnswers.clear()
                    isExamActive = true
                }
            ) { Text("快速測驗 (15分)") }
        }

        Spacer(Modifier.height(20.dp))
        Text("歷次模擬考成績紀錄 (${records.size})", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))

        val dateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(records) { rec ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(16.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(rec.mode, fontWeight = FontWeight.Bold)
                            Text("聽力: ${rec.listeningScore} | 閱讀: ${rec.readingScore}", style = MaterialTheme.typography.bodyMedium)
                            Text(dateFormat.format(Date(rec.dateTimestamp)), style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                        }
                        Text(
                            text = "${rec.totalScore} 分",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

// ----------------------------------------------------------------------------
// 分頁 3：學習進度與艾賓浩斯遺忘曲線 (SM-2) 智慧複習
// ----------------------------------------------------------------------------
@Composable
fun SpacedReviewScreen(dao: LearningDao, dueVocabs: List<VocabularyEntity>) {
    val scope = rememberCoroutineScope()
    var showAnswer by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("遺忘曲線今日待複習單字：${dueVocabs.size} 個", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        if (dueVocabs.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF2E7D32), modifier = Modifier.size(48.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("太棒了！目前所有單字皆在記憶保留期內，無需複習。", fontWeight = FontWeight.Medium)
                }
            }
        } else {
            val currentWord = dueVocabs.first()
            Card(modifier = Modifier.fillMaxWidth(), elevation = CardDefaults.cardElevation(4.dp)) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text("已連續複習次數：${currentWord.repetitions} 次 | 目前間隔：${currentWord.intervalDays} 天", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    Spacer(Modifier.height(16.dp))
                    Text(currentWord.word, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(16.dp))

                    if (!showAnswer) {
                        Button(onClick = { showAnswer = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("顯示英文解釋與例句")
                        }
                    } else {
                        Text("Definition: ${currentWord.englishDefinition}", fontWeight = FontWeight.Medium, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("Example: "${currentWord.exampleSentence}"", color = Color.DarkGray)
                        Spacer(Modifier.height(20.dp))
                        Text("請評估記憶程度（系統將依遺忘曲線安排下次複習）：", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        dao.updateVocabulary(SpacedRepetitionEngine.calculateNextReview(currentWord, 1))
                                        showAnswer = false
                                    }
                                }
                            ) { Text("忘記 (1天後)") }

                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF57C00)),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        dao.updateVocabulary(SpacedRepetitionEngine.calculateNextReview(currentWord, 3))
                                        showAnswer = false
                                    }
                                }
                            ) { Text("模糊 (較短)") }

                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF388E3C)),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        dao.updateVocabulary(SpacedRepetitionEngine.calculateNextReview(currentWord, 5))
                                        showAnswer = false
                                    }
                                }
                            ) { Text("熟記 (拉長)") }
                        }
                    }
                }
            }
        }
    }
}
