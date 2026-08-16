// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <stdint.h>

#include <string>
#include <vector>

#include "base/android/jni_string.h"
#include "base/files/file.h"
#include "base/files/file_path.h"
#include "base/logging.h"
#include "third_party/zstd/src/lib/zstd.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "chrome/android/chrome_jni_headers/ArchiveCodec_jni.h"

namespace android_backup {

namespace {

// Long-distance matching window. 2^27 = 128 MB, which is what makes the
// "smallest" mode worth its cost: profile archives carry duplicate blobs far
// apart in the stream, and only a window this large finds them. Compression and
// decompression must agree, so both sides use this constant.
constexpr int kLongWindowLog = 27;

// Buffers sized from zstd's own recommendations rather than a round number:
// smaller reads cost syscalls, larger ones buy nothing.
size_t InputBufferSize() {
  return ZSTD_CStreamInSize();
}

bool ReadChunk(base::File& file, std::vector<char>& buffer, size_t* read_size) {
  std::optional<size_t> result =
      file.ReadAtCurrentPos(base::as_writable_byte_span(buffer));
  if (!result.has_value()) {
    return false;
  }
  *read_size = result.value();
  return true;
}

// Takes the buffer rather than a pointer and length: constructing a span from a
// raw pointer trips -Wunsafe-buffer-usage, which is an error in a stock
// Chromium build even though this tree tolerates warnings.
bool WriteAll(base::File& file, const std::vector<char>& buffer, size_t size) {
  return file.WriteAtCurrentPosAndCheck(
      base::as_byte_span(base::span(buffer).first(size)));
}

}  // namespace

// Compresses `source` to `dest`. `level` is a zstd compression level; when
// `long_mode` is set, long-distance matching is enabled, which is slower but
// finds duplicate content across the whole archive.
static jboolean JNI_ArchiveCodec_Compress(JNIEnv* env,
                                          const std::string& source,
                                          const std::string& dest,
                                          jint level,
                                          jboolean long_mode) {
  base::File in(base::FilePath(source),
                base::File::FLAG_OPEN | base::File::FLAG_READ);
  base::File out(base::FilePath(dest),
                 base::File::FLAG_CREATE_ALWAYS | base::File::FLAG_WRITE);
  if (!in.IsValid() || !out.IsValid()) {
    LOG(ERROR) << "ArchiveCodec: cannot open files for compression";
    return false;
  }

  ZSTD_CCtx* ctx = ZSTD_createCCtx();
  if (!ctx) {
    return false;
  }
  ZSTD_CCtx_setParameter(ctx, ZSTD_c_compressionLevel, level);
  ZSTD_CCtx_setParameter(ctx, ZSTD_c_checksumFlag, 1);
  if (long_mode) {
    ZSTD_CCtx_setParameter(ctx, ZSTD_c_enableLongDistanceMatching, 1);
    ZSTD_CCtx_setParameter(ctx, ZSTD_c_windowLog, kLongWindowLog);
  }

  std::vector<char> in_buffer(InputBufferSize());
  std::vector<char> out_buffer(ZSTD_CStreamOutSize());
  bool ok = true;
  bool finished = false;

  while (ok && !finished) {
    size_t read_size = 0;
    if (!ReadChunk(in, in_buffer, &read_size)) {
      ok = false;
      break;
    }
    const bool last_chunk = read_size == 0;

    ZSTD_inBuffer input = {in_buffer.data(), read_size, 0};
    do {
      ZSTD_outBuffer output = {out_buffer.data(), out_buffer.size(), 0};
      const size_t remaining = ZSTD_compressStream2(
          ctx, &output, &input, last_chunk ? ZSTD_e_end : ZSTD_e_continue);
      if (ZSTD_isError(remaining)) {
        LOG(ERROR) << "ArchiveCodec: compress failed: "
                   << ZSTD_getErrorName(remaining);
        ok = false;
        break;
      }
      if (!WriteAll(out, out_buffer, output.pos)) {
        ok = false;
        break;
      }
      finished = last_chunk && remaining == 0;
    } while (ok && (input.pos < input.size || (last_chunk && !finished)));
  }

  ZSTD_freeCCtx(ctx);
  return ok && finished;
}

static jboolean JNI_ArchiveCodec_Decompress(JNIEnv* env,
                                            const std::string& source,
                                            const std::string& dest) {
  base::File in(base::FilePath(source),
                base::File::FLAG_OPEN | base::File::FLAG_READ);
  base::File out(base::FilePath(dest),
                 base::File::FLAG_CREATE_ALWAYS | base::File::FLAG_WRITE);
  if (!in.IsValid() || !out.IsValid()) {
    LOG(ERROR) << "ArchiveCodec: cannot open files for decompression";
    return false;
  }

  ZSTD_DCtx* ctx = ZSTD_createDCtx();
  if (!ctx) {
    return false;
  }
  // Accept the window the "smallest" mode may have used; without this a stream
  // compressed with long-distance matching is rejected at read time.
  ZSTD_DCtx_setParameter(ctx, ZSTD_d_windowLogMax, kLongWindowLog);

  std::vector<char> in_buffer(ZSTD_DStreamInSize());
  std::vector<char> out_buffer(ZSTD_DStreamOutSize());
  bool ok = true;
  bool saw_frame_end = false;

  while (ok) {
    size_t read_size = 0;
    if (!ReadChunk(in, in_buffer, &read_size)) {
      ok = false;
      break;
    }
    if (read_size == 0) {
      break;  // EOF.
    }

    ZSTD_inBuffer input = {in_buffer.data(), read_size, 0};
    while (input.pos < input.size) {
      ZSTD_outBuffer output = {out_buffer.data(), out_buffer.size(), 0};
      const size_t result = ZSTD_decompressStream(ctx, &output, &input);
      if (ZSTD_isError(result)) {
        LOG(ERROR) << "ArchiveCodec: decompress failed: "
                   << ZSTD_getErrorName(result);
        ok = false;
        break;
      }
      if (!WriteAll(out, out_buffer, output.pos)) {
        ok = false;
        break;
      }
      saw_frame_end = result == 0;
    }
  }

  ZSTD_freeDCtx(ctx);
  // A truncated archive decompresses without error until it simply stops, so
  // treat "stream never reached a frame boundary" as failure rather than
  // handing back a short file that looks like a valid profile.
  return ok && saw_frame_end;
}

}  // namespace android_backup

DEFINE_JNI(ArchiveCodec)
