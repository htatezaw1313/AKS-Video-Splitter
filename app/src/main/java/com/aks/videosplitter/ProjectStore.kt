package com.aks.videosplitter

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

object ProjectStore {

    fun getRootDir(context: Context): File {
        return File(context.filesDir, "aks_splitter_projects").apply { mkdirs() }
    }

    fun getProjectDir(context: Context, projectId: String): File {
        return File(getRootDir(context), projectId).apply { mkdirs() }
    }

    fun saveProjectJson(context: Context, project: JSONObject) {
        val id = project.getString("id")
        val dir = getProjectDir(context, id)
        val tmp = File(dir, "project.json.tmp")
        val dest = File(dir, "project.json")
        tmp.writeText(project.toString(), Charsets.UTF_8)
        tmp.renameTo(dest)
    }

    fun loadProjectJson(context: Context, projectId: String): JSONObject? {
        val f = File(getProjectDir(context, projectId), "project.json")
        if (!f.exists()) return null
        return try { JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Exception) { null }
    }

    fun listProjectsJson(context: Context): JSONArray {
        val root = getRootDir(context)
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val list = ArrayList<JSONObject>()
        for (d in dirs) {
            val f = File(d, "project.json")
            if (f.exists()) {
                try {
                    list.add(JSONObject(f.readText(Charsets.UTF_8)))
                } catch (_: Exception) {}
            }
        }
        list.sortByDescending { it.optLong("createdAt", 0L) }
        val arr = JSONArray()
        for (p in list) arr.put(p)
        return arr
    }

    fun deleteProject(context: Context, projectId: String): Boolean {
        val dir = File(getRootDir(context), projectId)
        return if (dir.exists()) dir.deleteRecursively() else false
    }

    fun savePartToGallery(context: Context, projectId: String, partFileName: String): Pair<Boolean, String> {
        val projDir = getProjectDir(context, projectId)
        val srcFile = File(projDir, partFileName)
        if (!srcFile.exists()) return Pair(false, "ဖိုင်မတွေ့ပါ")

        val proj = loadProjectJson(context, projectId)
        val projNameClean = (proj?.optString("name") ?: "AKS_Project")
            .substringBeforeLast(".")
            .replace(Regex("""[^a-zA-Z0-9._\- ]"""), "_")
            .take(40)
            .ifBlank { "AKS_Project" }

        val galleryFileName = "${projNameClean}_${partFileName}"

        return try {
            val savedPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, galleryFileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/AKS_Splitter/$projNameClean")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { os ->
                        FileInputStream(srcFile).use { fis -> fis.copyTo(os, 131072) }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    context.contentResolver.update(uri, values, null, null)
                    "Movies/AKS_Splitter/$projNameClean/$galleryFileName"
                } else {
                    return Pair(false, "Gallery ထဲသိမ်း၍မရပါ")
                }
            } else {
                val moviesDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "AKS_Splitter/$projNameClean"
                ).apply { mkdirs() }
                val dest = File(moviesDir, galleryFileName)
                srcFile.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                "Movies/AKS_Splitter/$projNameClean/$galleryFileName"
            }

            // Mark part as saved in project.json
            if (proj != null) {
                val parts = proj.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (p.optString("fileName") == partFileName) {
                            p.put("saved", true)
                            break
                        }
                    }
                    saveProjectJson(context, proj)
                }
            }
            Pair(true, savedPath)
        } catch (e: Exception) {
            Pair(false, e.localizedMessage ?: "Save error")
        }
    }
}
