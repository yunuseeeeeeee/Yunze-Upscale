package dev.yunze.upscale

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class UpscaleViewModel(application: Application) : AndroidViewModel(application) {

    enum class State { WAITING, WORKING, DONE, FAILED, CANCELLED }

    data class Photo(val uri: Uri, val state: State = State.WAITING)

    var photos by mutableStateOf(emptyList<Photo>())
        private set

    // null means "pick automatically"
    var model by mutableStateOf<UpscaleModel?>(null)

    var running by mutableStateOf(false)
        private set

    var progress by mutableFloatStateOf(0f)
        private set

    private var job: Job? = null

    private val app: Application get() = getApplication()

    fun selectPhotos(uris: List<Uri>) {
        if (!running) photos = uris.map { Photo(it) }
    }

    fun start() {
        if (running || photos.isEmpty()) return
        running = true
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                for (i in photos.indices) {
                    if (photos[i].state == State.DONE) continue
                    ensureActive()
                    mark(i, State.WORKING)
                    progress = 0f
                    mark(i, processOne(photos[i].uri))
                }
            } finally {
                running = false
            }
        }
    }

    fun cancel() {
        Upscaler.cancel()
        job?.cancel()
    }

    private fun mark(index: Int, state: State) {
        photos = photos.mapIndexed { i, p -> if (i == index) p.copy(state = state) else p }
    }

    private fun processOne(uri: Uri): State {
        val source = decode(uri) ?: return State.FAILED
        val chosen = model ?: ModelChooser.pick(source)
        val result = Upscaler.run(app, source, chosen) { progress = it }
        source.recycle()

        return when (result) {
            is Upscaler.Result.Done -> {
                val saved = saveToGallery(result.bitmap, outputName(uri, chosen.scale))
                result.bitmap.recycle()
                if (saved) State.DONE else State.FAILED
            }
            Upscaler.Result.Cancelled -> State.CANCELLED
            Upscaler.Result.Failed -> State.FAILED
        }
    }

    private fun decode(uri: Uri): Bitmap? = try {
        val source = ImageDecoder.createSource(app.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun outputName(uri: Uri, scale: Int): String {
        val name = app.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        return "${(name ?: "image").substringBeforeLast('.')}_x$scale"
    }

    private fun saveToGallery(bitmap: Bitmap, name: String): Boolean {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Yunze Upscale")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            val written = resolver.openOutputStream(target)?.use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)
            } ?: false
            if (!written) error("write failed")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(target, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(target, null, null)
            false
        }
    }
}

// Rough guess: flat-colour images (drawings, anime) use far fewer distinct
// colours than photos do. The user can always pick a model by hand.
object ModelChooser {
    fun pick(bitmap: Bitmap): UpscaleModel {
        val step = maxOf(1, maxOf(bitmap.width, bitmap.height) / 64)
        val seen = HashSet<Int>()
        var samples = 0

        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                val r = (c shr 20) and 0xF
                val g = (c shr 12) and 0xF
                val b = (c shr 4) and 0xF
                seen.add((r shl 8) or (g shl 4) or b)
                samples++
                x += step
            }
            y += step
        }

        val ratio = if (samples == 0) 1f else seen.size.toFloat() / samples
        return if (ratio < 0.12f) UpscaleModel.ANIME else UpscaleModel.PHOTO
    }
}
