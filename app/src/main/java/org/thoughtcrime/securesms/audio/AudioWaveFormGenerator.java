package org.thoughtcrime.securesms.audio;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.media.DecryptableUriMediaInput;
import org.thoughtcrime.securesms.mms.PartAuthority;
import org.thoughtcrime.securesms.providers.BlobProvider;
import org.thoughtcrime.securesms.util.MediaUtil;
import org.thoughtcrime.securesms.video.interfaces.MediaInput;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

@RequiresApi(api = 23)
public final class AudioWaveFormGenerator {

  private static final String TAG = Log.tag(AudioWaveFormGenerator.class);

  public static final  int BAR_COUNT       = 46;
  private static final int SAMPLES_PER_BAR = 4;

  private AudioWaveFormGenerator() {}

  @WorkerThread
  public static @NonNull AudioFileInfo generateWaveForm(@NonNull Context context, @NonNull Uri uri) throws IOException {
    String uriString = uri.toString().toLowerCase();
    String mimeTypeFromUri = BlobProvider.getMimeType(uri);
    String mimeTypeFromPartAuthority = PartAuthority.getAttachmentContentType(context, uri);
    
    String mimeTypeFromMediaUtil = MediaUtil.getMimeType(context, uri);
      boolean isLikelyWav = uriString.contains(".wav") || 
                          uriString.contains("audio/wav") || 
                          uriString.contains("audio/x-wav") ||
                          MediaUtil.AUDIO_WAV.equals(mimeTypeFromUri) ||
                          "audio/x-wav".equals(mimeTypeFromUri) ||
                          "audio/wav".equals(mimeTypeFromUri) ||
                          MediaUtil.AUDIO_WAV.equals(mimeTypeFromPartAuthority) ||
                          "audio/x-wav".equals(mimeTypeFromPartAuthority) ||
                          "audio/wav".equals(mimeTypeFromPartAuthority) ||
                          MediaUtil.AUDIO_WAV.equals(mimeTypeFromMediaUtil) ||
                          "audio/x-wav".equals(mimeTypeFromMediaUtil) ||
                          "audio/wav".equals(mimeTypeFromMediaUtil);
   
    if (!isLikelyWav && uriString.contains("/part/")) {
      Log.d("testinglogss", "Draft attachment detected but MIME type not WAV. Will try PCM path if MediaExtractor fails.");
    }
    
    Log.d(TAG, "generateWaveForm: URI: " + uri);
    Log.d("testinglogss", "generateWaveForm: MIME from BlobProvider: " + mimeTypeFromUri);
    Log.d("testinglogss", "generateWaveForm: MIME from PartAuthority: " + mimeTypeFromPartAuthority);
    Log.d("testinglogss", "generateWaveForm: MIME from MediaUtil: " + mimeTypeFromMediaUtil);
    Log.d("testinglogss", "generateWaveForm: isLikelyWav: " + isLikelyWav);
    
    try (MediaInput dataSource = DecryptableUriMediaInput.createForUri(context, uri)) {
      long[] wave        = new long[BAR_COUNT];
      int[]  waveSamples = new int[BAR_COUNT];

      MediaExtractor extractor;
      MediaFormat format;
      String mime;
      
      try {
        extractor = dataSource.createExtractor();

        if (extractor.getTrackCount() == 0) {
          if (isLikelyWav) {
            Log.d(TAG, "MediaExtractor found no tracks, but URI suggests WAV file. Using PCM path.");
            Log.d("testinglogss", "MediaExtractor: No tracks found, using PCM path for WAV");
            try {
              long fileSize = MediaUtil.getMediaSize(context, uri);
              Log.d("testinglogss", "MediaExtractor: File size: " + fileSize + " bytes");
              if (fileSize > 44) {
                long dataSize = fileSize - 44;
                long totalDurationUs = (dataSize * 1_000_000L) / (44100L * 1L * 2L);
                Log.d("testinglogss", "MediaExtractor: Calculated duration: " + totalDurationUs + " microseconds, calling generateWaveFormFromPcm");
                return generateWaveFormFromPcm(context, uri, totalDurationUs);
              } else {
                Log.w(TAG, "WAV file too small: " + fileSize);
                Log.d("testinglogss", "MediaExtractor: WAV file too small: " + fileSize);
              }
            } catch (Exception e) {
              Log.w(TAG, "Failed to get file size for WAV", e);
              Log.d("testinglogss", "MediaExtractor: Failed to get file size: " + e.getMessage());
            }
          } else {
            Log.d("testinglogss", "MediaExtractor: No tracks and not detected as WAV, throwing IOException");
          }
          throw new IOException("No audio track");
        }

        format = extractor.getTrackFormat(0);
        mime = format.getString(MediaFormat.KEY_MIME);
        Log.d(TAG, "MediaExtractor returned MIME type: " + mime + " for URI: " + uri);
      } catch (Exception e) {
        Log.w(TAG, "MediaExtractor failed with exception: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        Log.d("testinglogss", "MediaExtractor failed. isLikelyWav: " + isLikelyWav + ", URI: " + uri);
        
      
        boolean isDraftAttachment = uriString.contains("/part/");
        boolean shouldTryPcm = isLikelyWav || (isDraftAttachment && mimeTypeFromPartAuthority == null);
        
        if (shouldTryPcm) {
          Log.w(TAG, "MediaExtractor failed, trying PCM path as fallback.", e);
          Log.d("testinglogss", "Attempting PCM waveform generation as fallback (isLikelyWav: " + isLikelyWav + ", isDraftAttachment: " + isDraftAttachment + ")");
          try {
            long fileSize = MediaUtil.getMediaSize(context, uri);
            Log.d("testinglogss", "Got file size: " + fileSize + " bytes");
            if (fileSize > 44) {
              long dataSize = fileSize - 44;
              long totalDurationUs = (dataSize * 1_000_000L) / (44100L * 1L * 2L);
              Log.d("testinglogss", "Calculated duration: " + totalDurationUs + " microseconds, calling generateWaveFormFromPcm");
              return generateWaveFormFromPcm(context, uri, totalDurationUs);
            } else {
              Log.w(TAG, "File too small for WAV: " + fileSize);
              Log.d("testinglogss", "File too small for WAV: " + fileSize);
            }
          } catch (Exception e2) {
            Log.w(TAG, "Failed to calculate duration from file size", e2);
            Log.d("testinglogss", "Failed to calculate duration: " + e2.getClass().getSimpleName() + ": " + e2.getMessage());
            e2.printStackTrace();
          }
        } else {
          Log.d("testinglogss", "Not detected as WAV file and not a draft attachment, cannot use PCM fallback");
        }
        throw new IOException("Failed to extract media format", e);
      }

      if (!mime.startsWith("audio/")) {
        throw new IOException("Mime not audio");
      }
      
     
      boolean isWavByUri = uriString.contains(".wav") || 
                          uriString.contains("audio/wav") || 
                          uriString.contains("audio/x-wav") ||
                          uriString.contains("part/"); 
      
      boolean isPcmMime = "audio/pcm".equals(mime) || 
                         "audio/pcm_s16le".equals(mime) ||
                         "audio/raw".equals(mime);
      if (isWavByUri && !MediaUtil.AUDIO_WAV.equals(mime) && !"audio/x-wav".equals(mime) && !"audio/wav".equals(mime) && !isPcmMime) {
        Log.d(TAG, "Possible WAV file detected by URI pattern, but MediaExtractor returned: " + mime);
      }

      long totalDurationUs;
      
      if (!format.containsKey(MediaFormat.KEY_DURATION)) {
        if (MediaUtil.AUDIO_WAV.equals(mime) || "audio/x-wav".equals(mime) || "audio/wav".equals(mime)) {
          try {
            long fileSize = MediaUtil.getMediaSize(context, uri);
            if (fileSize > 44) {
              long dataSize = fileSize - 44;
              totalDurationUs = (dataSize * 1_000_000L) / (44100L * 1L * 2L);
              Log.d(TAG, "Calculated WAV duration from file size: " + fileSize + " bytes = " + totalDurationUs + " microseconds");
            } else {
              throw new IOException("WAV file too small");
            }
          } catch (Exception e) {
            Log.w(TAG, "Failed to calculate WAV duration from file size", e);
            throw new IOException("Unknown duration");
          }
        } else {
          throw new IOException("Unknown duration");
        }
      } else {
        totalDurationUs = format.getLong(MediaFormat.KEY_DURATION);
        
        if (totalDurationUs > 10_000_000_000L) { // > 10,000 seconds (2.7 hours) is suspicious
          if (MediaUtil.AUDIO_WAV.equals(mime) || "audio/x-wav".equals(mime) || "audio/wav".equals(mime)) {
            try {
              long fileSize = MediaUtil.getMediaSize(context, uri);
              if (fileSize > 44) {
                long dataSize = fileSize - 44;
                totalDurationUs = (dataSize * 1_000_000L) / (44100L * 1L * 2L);
                Log.d(TAG, "MediaExtractor returned invalid duration, calculated from file size: " + fileSize + " bytes = " + totalDurationUs + " microseconds");
              }
            } catch (Exception e) {
              Log.w(TAG, "Failed to recalculate WAV duration, using MediaExtractor value", e);
            }
          }
        }
      }

      boolean isWavFile = MediaUtil.AUDIO_WAV.equals(mime) || 
                         "audio/x-wav".equals(mime) || 
                         "audio/wav".equals(mime) ||
                         "audio/pcm".equals(mime) ||
                         "audio/pcm_s16le".equals(mime) ||
                         (isWavByUri && isPcmMime); // If URI suggests WAV and MIME is PCM
      
      if (isWavFile) {
        Log.d(TAG, "Detected WAV/PCM file (MIME: " + mime + ", URI: " + uri + "), using PCM waveform generation");
        return generateWaveFormFromPcm(context, uri, totalDurationUs);
      }

      MediaCodec codec;
      try {
        codec = MediaCodec.createDecoderByType(mime);
      } catch (IllegalArgumentException e) {
        Log.w(TAG, "Failed to create decoder for MIME type: " + mime, e);
        throw new IOException("Unsupported audio format: " + mime, e);
      }

      if (totalDurationUs == 0) {
        throw new IOException("Zero duration");
      }

      codec.configure(format, null, null, 0);
      codec.start();

      extractor.selectTrack(0);

      long                  kTimeOutUs      = 5000;
      MediaCodec.BufferInfo info            = new MediaCodec.BufferInfo();
      boolean               sawInputEOS     = false;
      boolean               sawOutputEOS    = false;
      int                   noOutputCounter = 0;

      while (!sawOutputEOS && noOutputCounter < 50) {
        noOutputCounter++;
        if (!sawInputEOS) {
          int inputBufIndex = codec.dequeueInputBuffer(kTimeOutUs);
          if (inputBufIndex >= 0) {
            ByteBuffer dstBuf             = codec.getInputBuffer(inputBufIndex);
            int        sampleSize         = extractor.readSampleData(dstBuf, 0);
            long       presentationTimeUs = 0;

            if (sampleSize < 0) {
              sawInputEOS = true;
              sampleSize  = 0;
            } else {
              presentationTimeUs = extractor.getSampleTime();
            }

            codec.queueInputBuffer(
              inputBufIndex,
              0,
              sampleSize,
              presentationTimeUs,
              sawInputEOS ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);

            if (!sawInputEOS) {
              int barSampleIndex = (int) (SAMPLES_PER_BAR * (wave.length * extractor.getSampleTime()) / totalDurationUs);
              sawInputEOS = !extractor.advance();
              int nextBarSampleIndex = (int) (SAMPLES_PER_BAR * (wave.length * extractor.getSampleTime()) / totalDurationUs);
              while (!sawInputEOS && nextBarSampleIndex == barSampleIndex) {
                sawInputEOS = !extractor.advance();
                if (!sawInputEOS) {
                  nextBarSampleIndex = (int) (SAMPLES_PER_BAR * (wave.length * extractor.getSampleTime()) / totalDurationUs);
                }
              }
            }
          }
        }

        int outputBufferIndex;
        do {
          outputBufferIndex = codec.dequeueOutputBuffer(info, kTimeOutUs);
          if (outputBufferIndex >= 0) {
            if (info.size > 0) {
              noOutputCounter = 0;
            }

            ByteBuffer buf = codec.getOutputBuffer(outputBufferIndex);
            int barIndex = (int) ((wave.length * info.presentationTimeUs) / totalDurationUs);
            long total = 0;
            for (int i = 0; i < info.size; i += 2 * 4) {
              short aShort = buf.getShort(i);
              total += Math.abs(aShort);
            }
            if (barIndex >= 0 && barIndex < wave.length) {
              wave[barIndex] += total;
              waveSamples[barIndex] += info.size / 2;
            }
            codec.releaseOutputBuffer(outputBufferIndex, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
              sawOutputEOS = true;
            }
          } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            Log.d(TAG, "output format has changed to " + codec.getOutputFormat());
          }
        } while (outputBufferIndex >= 0);
      }

      codec.stop();
      codec.release();
      extractor.release();

      float[] floats = new float[BAR_COUNT];
      byte[]  bytes  = new byte[BAR_COUNT];
      float   max    = 0;

      for (int i = 0; i < BAR_COUNT; i++) {
        if (waveSamples[i] == 0) continue;

        floats[i] = wave[i] / (float) waveSamples[i];
        if (floats[i] > max) {
          max = floats[i];
        }
      }

      for (int i = 0; i < BAR_COUNT; i++) {
        float normalized = floats[i] / max;
        bytes[i] = (byte) (255 * normalized);
      }

      return new AudioFileInfo(totalDurationUs, bytes);
    }
  }

 
  private static @NonNull AudioFileInfo generateWaveFormFromPcm(@NonNull Context context, @NonNull Uri uri, long totalDurationUs) throws IOException {
    Log.d(TAG, "generateWaveFormFromPcm: Starting PCM waveform generation for WAV file: " + uri);
    Log.d(TAG, "generateWaveFormFromPcm: Duration: " + totalDurationUs + " microseconds");
    
    long[] wave        = new long[BAR_COUNT];
    int[]  waveSamples = new int[BAR_COUNT];
    
    
    final int SAMPLE_RATE = 44100;
    final int BYTES_PER_SAMPLE = 2; 
    
    try (InputStream inputStream = PartAuthority.getAttachmentStream(context, uri)) {
      if (inputStream == null) {
        Log.e(TAG, "generateWaveFormFromPcm: Failed to open input stream for: " + uri);
        throw new IOException("Failed to open input stream");
      }
      Log.d(TAG, "generateWaveFormFromPcm: Successfully opened input stream");
      
      long skipped = 0;
      while (skipped < 44) {
        long result = inputStream.skip(44 - skipped);
        if (result <= 0) {
          Log.e(TAG, "generateWaveFormFromPcm: Failed to skip WAV header, skipped: " + skipped);
          throw new IOException("Failed to skip WAV header");
        }
        skipped += result;
      }
      Log.d(TAG, "generateWaveFormFromPcm: Skipped WAV header (44 bytes)");
      
      long totalSamples = (totalDurationUs * SAMPLE_RATE) / 1_000_000L;
      long samplesPerBar = Math.max(1, totalSamples / BAR_COUNT);
      Log.d(TAG, "generateWaveFormFromPcm: Total samples: " + totalSamples + ", samples per bar: " + samplesPerBar);
      
      byte[] buffer = new byte[8192]; 
      long totalSamplesRead = 0;
      long totalBytesRead = 0;
      
      int bytesRead;
      while ((bytesRead = inputStream.read(buffer)) > 0) {
        totalBytesRead += bytesRead;
        int samplesInBuffer = bytesRead / BYTES_PER_SAMPLE;
        for (int i = 0; i < samplesInBuffer; i++) {
          int byteOffset = i * BYTES_PER_SAMPLE;
          if (byteOffset + 1 < bytesRead) {
            short sample = (short) ((buffer[byteOffset] & 0xFF) | ((buffer[byteOffset + 1] & 0xFF) << 8));
            int amplitude = Math.abs(sample);
            
            int barIndex = (int) (totalSamplesRead / samplesPerBar);
            if (barIndex >= 0 && barIndex < BAR_COUNT) {
              wave[barIndex] += amplitude;
              waveSamples[barIndex]++;
            }
            
            totalSamplesRead++;
          }
        }
      }
      Log.d(TAG, "generateWaveFormFromPcm: Read " + totalBytesRead + " bytes, processed " + totalSamplesRead + " samples");
    } catch (Exception e) {
      Log.e(TAG, "generateWaveFormFromPcm: Exception while reading PCM data", e);
      throw e;
    }
    
    float[] floats = new float[BAR_COUNT];
    byte[]  bytes  = new byte[BAR_COUNT];
    float   max    = 0;

    for (int i = 0; i < BAR_COUNT; i++) {
      if (waveSamples[i] == 0) continue;

      floats[i] = wave[i] / (float) waveSamples[i];
      if (floats[i] > max) {
        max = floats[i];
      }
    }

    for (int i = 0; i < BAR_COUNT; i++) {
      float normalized = max > 0 ? floats[i] / max : 0;
      bytes[i] = (byte) (255 * normalized);
    }

    int nonEmptyBars = 0;
    for (int i = 0; i < BAR_COUNT; i++) {
      if (waveSamples[i] > 0) nonEmptyBars++;
    }
    Log.d(TAG, "generateWaveFormFromPcm: Generated waveform - " + nonEmptyBars + " non-empty bars out of " + BAR_COUNT);
    
    if (nonEmptyBars == 0) {
      Log.w(TAG, "generateWaveFormFromPcm: WARNING - No waveform data generated! All bars are empty.");
    }
    
    return new AudioFileInfo(totalDurationUs, bytes);
  }
}
