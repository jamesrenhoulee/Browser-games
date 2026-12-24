#!/usr/bin/env bash
# Builds the Japanese text-recognition model for the app and publishes it as release "ocr-models-ja".
# PaddleOCR PP-OCRv3 Japanese recogniser (Apache-2.0) -> ONNX with its character dictionary embedded as model metadata
# (key "character"), which is where the app reads it from. The detection model is shared with the Chinese pack.
set -euo pipefail
TAG=ocr-models-ja
export GH_REPO="${GH_REPO:-${GITHUB_REPOSITORY:-jamesrenhoulee/Browser-games}}"
if gh release view "$TAG" >/dev/null 2>&1; then echo "release $TAG exists; skipping"; exit 0; fi
W=$(mktemp -d); cd "$W"
python3 -m pip install --quiet "numpy<2" "protobuf<4" paddlepaddle==2.6.2 paddle2onnx==1.3.1 onnx==1.16.2 onnxruntime
curl -fsSL -o rec.tar https://paddleocr.bj.bcebos.com/PP-OCRv3/multilingual/japan_PP-OCRv3_rec_infer.tar
tar xf rec.tar
curl -fsSL -o japan_dict.txt https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/release/2.6/ppocr/utils/dict/japan_dict.txt
ls japan_PP-OCRv3_rec_infer
paddle2onnx --model_dir japan_PP-OCRv3_rec_infer --model_filename inference.pdmodel --params_filename inference.pdiparams \
  --save_file japan_raw.onnx --opset_version 11 --input_shape_dict "{'x':[-1,3,48,-1]}" --enable_onnx_checker True
python3 -I - <<'PY'
import onnx, onnxruntime as ort, numpy as np
chars = open('japan_dict.txt', encoding='utf-8').read().split('\n')
while chars and chars[-1] == '': chars.pop()
m = onnx.load('japan_raw.onnx')
p = m.metadata_props.add(); p.key = 'character'; p.value = '\n'.join(chars)
onnx.save(m, 'japan_PP-OCRv3_rec_infer.onnx')
s = ort.InferenceSession('japan_PP-OCRv3_rec_infer.onnx')
out = s.run(None, {s.get_inputs()[0].name: np.zeros((1, 3, 48, 200), np.float32)})[0]
print('dictionary', len(chars), 'output', out.shape)
# blank + dictionary (+ space) must equal the number of classes
assert out.shape[2] in (len(chars) + 1, len(chars) + 2), 'dictionary does not match the model output'
out2 = s.run(None, {s.get_inputs()[0].name: np.zeros((1, 3, 48, 96), np.float32)})[0]   # dynamic width
print('dynamic width ok', out2.shape)
PY
echo "PP-OCRv3 Japanese text recognition model (PaddleOCR, Apache-2.0), converted to ONNX." > NOTICE.txt
gh release create "$TAG" --title "OCR models: Japanese (PP-OCRv3 ONNX)" \
  --notes "Japanese recogniser used by the Translator app (Apache-2.0). See NOTICE.txt." \
  japan_PP-OCRv3_rec_infer.onnx NOTICE.txt
