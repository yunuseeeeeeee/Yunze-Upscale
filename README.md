# Yunze Upscale

An Android app that upscales photos on the device. Nothing is uploaded anywhere.

Pick one or more photos, choose a model (or leave it on Auto) and the results
are saved to `Pictures/Yunze Upscale`. Inference runs on the GPU through
[NCNN](https://github.com/Tencent/ncnn) and Vulkan, and falls back to the CPU
if the GPU can't handle it. Large photos are processed in tiles to keep memory
use down.

## Models

The app bundles the pre-trained [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN)
models in NCNN format:

- `realesrgan-x4plus` for photos
- `realesrgan-x4plus-anime` for drawings and anime
- `realesr-animevideov3` (x2, x3, x4) as faster options

## Building

The workflow in `.github/workflows/build.yml` downloads NCNN and the models,
builds the APK and attaches it to the run as an artifact.

To build locally, put the NCNN Android package under
`app/src/main/cpp/ncnn/arm64-v8a` and the model files under
`app/src/main/assets/models`, then run `gradle :app:assembleDebug`.

## Limits

- arm64 devices only, Android 10 or newer.
- Results are capped at about 64 megapixels; larger ones are shrunk first.
- Processing stops if the app is closed.

## License

MIT, see `LICENSE`. NCNN and Real-ESRGAN are BSD-3-Clause licensed.
