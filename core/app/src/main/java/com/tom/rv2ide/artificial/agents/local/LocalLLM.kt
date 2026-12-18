/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
*/

package com.tom.rv2ide.artificial.agents.local

import android.content.Context
import com.tom.rv2ide.artificial.agents.AIAgent
import com.tom.rv2ide.artificial.agents.AIAgentRegistry
import com.tom.rv2ide.artificial.agents.ModificationAttempt
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.secrets.ApiKey
import com.tom.rv2ide.artificial.rules.WritingRules
import com.tom.rv2ide.artificial.project.awareness.ProjectTreeResult
import com.tom.rv2ide.artificial.file.AIFileWriter
import com.tom.rv2ide.artificial.file.FileWriteResult
import com.tom.rv2ide.managers.PreferenceManager
import com.tom.rv2ide.app.BaseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.TimeUnit

class LocalLLM : AIAgent {

  private var baseUrl: String? = null
  private var modelName: String? = null
  private val httpClient = OkHttpClient.Builder()
      .connectTimeout(60, TimeUnit.SECONDS)
      .readTimeout(120, TimeUnit.SECONDS)
      .writeTimeout(60, TimeUnit.SECONDS)
      .build()
  private val writingRules = WritingRules.Instructions()
  private var projectTreeResult: ProjectTreeResult? = null
  private var fileWriter: AIFileWriter? = null
  private val conversationHistory = mutableListOf<ConversationMessage>()
  private val modificationHistory = mutableListOf<ModificationAttempt>()
  private var currentAttemptCount = 0
  private val maxRetryAttempts = 3
  private var agents: Agents? = null
  override val providerId = "localllm"
  override val providerName = "Local LLM"

  companion object {
      private const val MAX_PROMPT_CHARS = 12000
      private const val MAX_SYSTEM_CHARS = 5000
      private const val MAX_PROJECT_TREE_CHARS = 1800
      private const val MAX_FILE_CHARS = 2200
      private const val MAX_TOTAL_FILE_CHARS = 5200
      private const val MAX_CONTEXT_CHARS = 1200
      private const val MAX_HISTORY_CHARS = 1600
      private const val MAX_HISTORY_MESSAGES = 4

      fun registerAgent() {
          AIAgentRegistry.register("localllm", object : AIAgentRegistry.AgentFactory {
              override fun create(context: Context): AIAgent {
                  return LocalLLM()
              }
              
              override fun hasValidApiKey(): Boolean {
                  val prefs = BaseApplication.getBaseInstance().prefManager
                  val url = prefs.getString("local_llm_base_url", null)
                  val model = prefs.getString("local_llm_model_name", null)
                  android.util.Log.d("LocalLLM", "hasValidApiKey check: url=$url, model=$model")
                  return url != null && url.isNotEmpty() && model != null && model.isNotEmpty()
              }
              
              override fun getApiKey(): String? {
                  return "local"
              }
          })
      }
  }
  
  override fun initialize(apiKey: String, context: Context) {
      try {
          agents = Agents(context)
          val prefs = BaseApplication.getBaseInstance().prefManager
          baseUrl = prefs.getString("local_llm_base_url", null)
          modelName = prefs.getString("local_llm_model_name", null)
          
          android.util.Log.d("LocalLLM", "Initialized with baseUrl=$baseUrl, model=$modelName")
          
          if (baseUrl == null || baseUrl!!.isEmpty() || modelName == null || modelName!!.isEmpty()) {
              throw IllegalStateException("Local LLM not configured. Please set base URL and model name.")
          }
      } catch (e: Exception) {
          throw e
      }
  }
  
  override fun isInitialized(): Boolean = baseUrl != null && baseUrl!!.isNotEmpty() && modelName != null && modelName!!.isNotEmpty()
  

  override fun reinitializeWithNewModel(apiKey: String, context: Context) {
    initialize(apiKey, context)
  }

  override fun setContext(context: Context) {
    fileWriter = AIFileWriter(context)
  }

  override fun setProjectData(projectTreeResult: ProjectTreeResult) {
    this.projectTreeResult = projectTreeResult
  }

  override fun clearConversation() {
    conversationHistory.clear()
    modificationHistory.clear()
    currentAttemptCount = 0
  }

  override fun recordModification(filePath: String, oldContent: String?, newContent: String, success: Boolean) {
    modificationHistory.add(
        ModificationAttempt(
            timestamp = System.currentTimeMillis(),
            filePath = filePath,
            previousContent = oldContent,
            newContent = newContent,
            attemptNumber = currentAttemptCount,
            success = success
        )
    )
  }

  override fun undoLastModification(): Boolean {
    if (modificationHistory.isEmpty()) return false
    
    val lastMod = modificationHistory.lastOrNull { it.success } ?: return false
    
    if (lastMod.previousContent != null) {
      val result = writeFile(lastMod.filePath, lastMod.previousContent)
      if (result is FileWriteResult.Success) {
        modificationHistory.removeAt(modificationHistory.lastIndexOf(lastMod))
        return true
      }
    } else {
      try {
        File(lastMod.filePath).delete()
        modificationHistory.removeAt(modificationHistory.lastIndexOf(lastMod))
        return true
      } catch (e: Exception) {
        return false
      }
    }
    return false
  }

  override fun getModificationHistory(): List<ModificationAttempt> {
    return modificationHistory.toList()
  }

  override fun resetAttemptCount() {
    currentAttemptCount = 0
  }

  override fun incrementAttemptCount() {
    currentAttemptCount++
  }

  override fun getCurrentAttemptCount(): Int = currentAttemptCount

  override fun canRetry(): Boolean = currentAttemptCount < maxRetryAttempts

  private fun isUserRequestingCorrection(message: String): Boolean {
    val correctionKeywords = listOf(
        "wrong", "not what", "mistake", "error", "incorrect", 
        "that's not", "not right", "fix", "undo", "revert",
        "different", "try again", "not working"
    )
    return correctionKeywords.any { message.lowercase().contains(it) }
  }

  override suspend fun generateCode(
      prompt: String,
      context: String?,
      language: String,
      projectStructure: String?,
    ): Result<String> =
      withContext(Dispatchers.IO) {
        try {
          if (baseUrl.isNullOrEmpty() || modelName.isNullOrEmpty()) {
              return@withContext Result.failure(
                  IllegalStateException("Local LLM not configured")
              )
          }

          val needsCorrection = isUserRequestingCorrection(prompt)
          val fileContents = readRelevantFiles(prompt)
          val fullPrompt = buildBoundedPrompt(prompt, context, fileContents, needsCorrection)

          val messages = JSONArray()
          messages.put(JSONObject().apply {
            put("role", "system")
            put("content", takeTail(writingRules.useThis(), MAX_SYSTEM_CHARS))
          })
          messages.put(JSONObject().apply {
            put("role", "user")
            put("content", fullPrompt)
          })

          val requestBody = JSONObject().apply {
            put("model", modelName)
            put("messages", messages)
            put("temperature", 0.7)
            put("max_tokens", 640)
            put("stream", false)
          }

          val request = Request.Builder()
              .url("$baseUrl/v1/chat/completions")
              .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
              .build()

          val response = try {
            httpClient.newCall(request).execute()
          } catch (e: Exception) {
            val errorMessage = e.message ?: ""
            when {
              errorMessage.contains("timeout") ||
              errorMessage.contains("connect") -> 
                throw com.tom.rv2ide.artificial.exceptions.RateLimitException(
                  "Connection timeout. Please check your local server."
                )
              else -> throw e
            }
          }

          if (!response.isSuccessful) {
            val errorBody = response.body?.string() ?: "Unknown error"
            return@withContext Result.failure(
              Exception("Local LLM error ${response.code}: $errorBody")
            )
          }

          val responseBody = response.body?.string() ?: ""
          val jsonResponse = JSONObject(responseBody)
          
          val generatedResponse = jsonResponse
              .getJSONArray("choices")
              .getJSONObject(0)
              .getJSONObject("message")
              .getString("content")

          if (generatedResponse.isBlank()) {
            return@withContext Result.failure(Exception("Empty response from Local LLM"))
          }

          conversationHistory.add(ConversationMessage("user", prompt))
          conversationHistory.add(ConversationMessage("assistant", generatedResponse))

          if (conversationHistory.size > 20) {
            conversationHistory.removeAt(0)
            conversationHistory.removeAt(0)
          }

          Result.success(generatedResponse)
        } catch (e: com.tom.rv2ide.artificial.exceptions.RateLimitException) {
          Result.failure(e)
        } catch (e: com.tom.rv2ide.artificial.exceptions.QuotaExceededException) {
          Result.failure(e)
        } catch (e: com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException) {
          Result.failure(e)
        } catch (e: Exception) {
          Result.failure(e)
        }
      }

  private fun takeTail(value: String, maxChars: Int): String =
      if (value.length <= maxChars) value else value.takeLast(maxChars)

  private fun readRelevantFiles(prompt: String): Map<String, String> {
    val tree = projectTreeResult?.tree ?: return emptyMap()
    val candidates = tree.lines().map { it.trim() }.filter { path ->
      val lower = path.lowercase()
      path.isNotBlank() &&
      (lower.endsWith(".kt") || lower.endsWith(".java") || lower.endsWith(".xml") ||
       lower.endsWith(".gradle") || lower.endsWith(".gradle.kts")) &&
      !lower.contains("/build/") && !lower.contains("/.gradle/")
    }
    val keywords = Regex("[A-Za-z_][A-Za-z0-9_]{2,}")
        .findAll(prompt.lowercase()).map { it.value }.toSet()
    val selected = candidates.mapIndexed { index, path ->
      val lower = path.lowercase()
      val score = keywords.count { lower.contains(it) } * 10 +
          (if (lower.contains("mainactivity") || lower.contains("manifest")) 2 else 0)
      Triple(path, score, index)
    }.sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }.thenBy { it.third })
      .take(5).map { it.first }

    val result = linkedMapOf<String, String>()
    var total = 0
    for (path in selected) {
      if (total >= MAX_TOTAL_FILE_CHARS) break
      val file = File(path)
      if (!file.isFile) continue
      try {
        val limit = minOf(MAX_FILE_CHARS, MAX_TOTAL_FILE_CHARS - total)
        val raw = file.readText()
        val content = if (raw.length > limit) raw.take(limit) + "\n/* ... truncated ... */" else raw
        result[path] = content
        total += content.length
      } catch (_: Exception) {
      }
    }
    return result
  }

  private fun buildBoundedPrompt(
      prompt: String,
      context: String?,
      fileContents: Map<String, String>,
      needsCorrection: Boolean
  ): String {
    val tree = takeTail(projectTreeResult?.tree.orEmpty(), MAX_PROJECT_TREE_CHARS)
    val historyText = buildString {
      var remaining = MAX_HISTORY_CHARS
      for (msg in conversationHistory.takeLast(MAX_HISTORY_MESSAGES).asReversed()) {
        if (remaining <= 0) break
        val entry = "${msg.role.uppercase()}: ${takeTail(msg.content, minOf(remaining, 700))}\n\n"
        append(entry)
        remaining -= entry.length
      }
    }.trim()
    val prefix = buildString {
      if (tree.isNotBlank()) append("=== PROJECT STRUCTURE (LIMITED) ===\n").append(tree).append("\n\n")
      if (fileContents.isNotEmpty()) {
        append("=== RELEVANT FILE CONTENT ===\n")
        fileContents.forEach { (path, content) ->
          append("FILE: ").append(path).append("\n").append(content).append("\n\n")
        }
      }
      if (!context.isNullOrBlank()) append("=== ADDITIONAL CONTEXT ===\n").append(takeTail(context, MAX_CONTEXT_CHARS)).append("\n\n")
      if (historyText.isNotBlank()) append("=== RECENT HISTORY ===\n").append(historyText).append("\n\n")
      if (needsCorrection && modificationHistory.isNotEmpty()) {
        append("=== CORRECTION REQUIRED ===\n")
        modificationHistory.takeLast(2).forEach { attempt ->
          append("Attempt ${attempt.attemptNumber}: ${attempt.filePath}; ")
          append(if (attempt.success) "applied but rejected" else "failed").append("\n")
        }
        append("Use a different approach.\n\n")
      }
      if (currentAttemptCount > 0) append("RETRY ATTEMPT $currentAttemptCount/$maxRetryAttempts\n\n")
    }
    val userSection = "=== USER REQUEST ===\n" + takeTail(prompt, MAX_PROMPT_CHARS / 2)
    val available = (MAX_PROMPT_CHARS - userSection.length).coerceAtLeast(0)
    return takeTail(prefix, available) + userSection
  }

  fun readFile(filePath: String): String? {
    return try {
      if (File(filePath).exists()) {
        File(filePath).readText()
      } else {
        projectTreeResult?.readFileContent(File(filePath).name)
      }
    } catch (e: Exception) {
      null
    }
  }

  override fun writeFile(filePath: String, content: String): FileWriteResult {
    val writer = fileWriter ?: return FileWriteResult.Error("File writer not initialized")
    return writer.writeFile(filePath, content, createBackup = true)
  }
  
  fun parseAndApplyModifications(response: String, capturedStates: Map<String, String>): List<FileModification> {
    val modifications = mutableListOf<FileModification>()
    val parser = com.tom.rv2ide.artificial.parser.SnippetParser()
    
    if (response.contains("FILE_TO_MODIFY:")) {
      val lines = response.lines()
      var currentFile: String? = null
      val contentBuilder = StringBuilder()
      var inContent = false
      
      for (line in lines) {
        if (line.startsWith("FILE_TO_MODIFY:")) {
          if (currentFile != null && contentBuilder.isNotEmpty()) {
            val rawContent = contentBuilder.toString().trim()
            val cleanedContent = parser.cleanFileContent(rawContent)
            val previousContent = capturedStates[currentFile]
            val writeResult = writeFile(currentFile, cleanedContent)
            
            val success = writeResult is FileWriteResult.Success
            recordModification(currentFile, previousContent, cleanedContent, success)
            
            modifications.add(FileModification(currentFile, cleanedContent, writeResult))
          }
          
          currentFile = line.substringAfter("FILE_TO_MODIFY:").trim()
          contentBuilder.clear()
          inContent = true
        } else if (inContent) {
          contentBuilder.append(line).append("\n")
        }
      }
      
      if (currentFile != null && contentBuilder.isNotEmpty()) {
        val rawContent = contentBuilder.toString().trim()
        val cleanedContent = parser.cleanFileContent(rawContent)
        val previousContent = capturedStates[currentFile]
        val writeResult = writeFile(currentFile, cleanedContent)
        
        val success = writeResult is FileWriteResult.Success
        recordModification(currentFile, previousContent, cleanedContent, success)
        
        modifications.add(FileModification(currentFile, cleanedContent, writeResult))
      }
    }
    
    return modifications
  }

}

data class ConversationMessage(
    val role: String,
    val content: String
)

data class FileModification(
    val filePath: String,
    val content: String,
    val writeResult: FileWriteResult
)