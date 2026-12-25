package com.example.offlineenglishapp

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

data class Question(
    val id: Int, val part: Int, val isListening: Boolean, val image: String?,
    val context: String, val question: String, val options: List<String>,
    val correct: Int, val explanation: String
)

fun loadQuestions(c: Context): List<Question> {
    val text = c.assets.open("toeic_part1_to_7_bank.json").bufferedReader().use { it.readText() }
    val a = JSONArray(text)
    return List(a.length()) { i ->
        val o = a.getJSONObject(i)
        val opts = o.getJSONArray("options")
        Question(
            o.getInt("id"), o.getInt("part"), o.getBoolean("isListening"),
            if (o.isNull("imageAssetName")) null else o.getString("imageAssetName"),
            o.getString("contextText"), o.getString("question"),
            List(opts.length()) { opts.getString(it) },
            o.getInt("correctIndex"), o.getString("explanation")
        )
    }
}

@Entity
data class Answer(@PrimaryKey val questionId: Int, val correct: Boolean)

@Dao
interface AnswerDao {
    @Query("SELECT * FROM Answer") fun all(): Flow<List<Answer>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun save(a: Answer)
    @Query("DELETE FROM Answer") suspend fun clear()
}

@Database(entities = [Answer::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): AnswerDao
}
