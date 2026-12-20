package dev.yunze.upscale

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import kotlin.math.sqrt

enum class UpscaleModel(val assetName: String, val scale: Int, val labelRes: Int) {
    PHOTO("realesrgan-x4plus", 4, R.string.model_photo),
    ANIME("realesrgan-x4plus-anime", 4, R.string.model_anime),
    FAST_X4("realesr-animevideov3-x4", 4, R.string.model_fast_x4),
    FAST_X3("realesr-animevideov3-x3", 3, R.string.model_fast_x3),
    FAST_X2("realesr-animevideov3-x2", 2, R.string.model_fast_x2),
}

object Upscaler {

    fun interface Progress {
        fun onProgress(value: Float)
    }

    sealed interface Result {
        class Done(val bitmap: Bitmap) : Result
        object Cancelled : Result
        object Failed : Result
    }

    // Results larger than this get the source shrunk first, otherwise
    // the output bitmap would not fit in memory on most phones.
    private const val MAX_OUTPUT_PIXELS = 64_000_000L

    private var gpuChecked = false
    private var gpuAvailable = false

    init {
        System.loadLibrary("upscaler")
    }

    private external fun nativeInit(): Boolean
    private external fun nativeLoadModel(assets: AssetManager, name: String, useGpu: Boolean): Boolean
    private external fun nativeUpscale(
        input: Bitmap,
        output: Bitmap,
        scale: Int,
        tile: Int,
        listener: Progress,
    ): Int
    private external fun nativeCancel()
    private external fun nativeRelease()

    @Synchronized
    private fun hasGpu(): Boolean {
        if (!gpuChecked) {
            gpuAvailable = nativeInit()
            gpuChecked = true
        }
        return gpuAvailable
    }

    fun cancel() = nativeCancel()

    @Synchronized
    fun run(
        context: Context,
        source: Bitmap,
        model: UpscaleModel,
        onProgress: (Float) -> Unit,
    ): Result {
        val scale = model.scale
        var input = source

        val outputPixels = source.width.toLong() * source.height * scale * scale
        if (outputPixels > MAX_OUTPUT_PIXELS) {
            val factor = sqrt(MAX_OUTPUT_PIXELS.toDouble() / outputPixels)
            input = Bitmap.createScaledBitmap(
                source,
                (source.width * factor).toInt().coerceAtLeast(1),
                (source.height * factor).toInt().coerceAtLeast(1),
                true,
            )
        }

        try {
            // Smaller tiles use less GPU memory; the last resort is the CPU.
            val plans = if (hasGpu()) {
                listOf(true to 200, true to 100, true to 50, false to 100)
            } else {
                listOf(false to 100)
            }

            for ((gpu, tile) in plans) {
                if (!nativeLoadModel(context.assets, "models/${model.assetName}", gpu)) {
                    return Result.Failed
                }
                val output = try {
                    Bitmap.createBitmap(
                        input.width * scale,
                        input.height * scale,
                        Bitmap.Config.ARGB_8888,
                    )
                } catch (e: OutOfMemoryError) {
                    return Result.Failed
                }

                val code = nativeUpscale(input, output, scale, tile) { onProgress(it) }
                when (code) {
                    0 -> return Result.Done(output)
                    1 -> {
                        output.recycle()
                        return Result.Cancelled
                    }
                    else -> output.recycle()
                }
            }
            return Result.Failed
        } finally {
            if (input !== source) input.recycle()
        }
    }
}
