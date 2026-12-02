#!/bin/zsh
# Valmistab värske klooni ehituseks: whisper.cpp alammoodul + paik, sherpa-onnx AAR, kõnelejate mudelid.
set -e
cd "$(dirname "$0")/.."
git submodule update --init vendor/whisper.cpp
# abort_callback ka kodeerija/dekoodri graafile (dikteerimise jooksva teksti kiire katkestus)
if git -C vendor/whisper.cpp apply --check ../../patches/whisper-cpp-abort-callback.patch 2>/dev/null; then
  git -C vendor/whisper.cpp apply ../../patches/whisper-cpp-abort-callback.patch
fi
B=https://github.com/k2-fsa/sherpa-onnx/releases/download
mkdir -p app/libs app/src/main/assets/diar
[ -f app/libs/sherpa-onnx.aar ] || curl -sSLf -o app/libs/sherpa-onnx.aar $B/v2.0.1/sherpa-onnx-static-link-onnxruntime-2.0.1.aar
if [ ! -f app/src/main/assets/diar/segmentation.int8.onnx ]; then
  T=$(mktemp -d); curl -sSLf -o $T/seg.tar.bz2 $B/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2
  tar xjf $T/seg.tar.bz2 -C $T
  cp $T/sherpa-onnx-pyannote-segmentation-3-0/model.int8.onnx app/src/main/assets/diar/segmentation.int8.onnx
  cp $T/sherpa-onnx-pyannote-segmentation-3-0/LICENSE app/src/main/assets/diar/LICENSE-pyannote-segmentation
fi
[ -f app/src/main/assets/diar/embedding.onnx ] || curl -sSLf -o app/src/main/assets/diar/embedding.onnx $B/speaker-recongition-models/wespeaker_en_voxceleb_resnet34_LM.onnx
echo "OK"
