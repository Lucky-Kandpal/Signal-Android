package org.thoughtcrime.securesms.audio;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.ParcelFileDescriptor;
import android.os.Process;

import org.signal.core.util.StreamUtil;
import org.signal.core.util.logging.Log;

import java.io.IOException;
import java.io.OutputStream;


public class WavRecorder implements Recorder {

  private static final String TAG = Log.tag(WavRecorder.class);

  private static final int SAMPLE_RATE = 44100;
  private static final int CHANNELS = 1;
  private static final int BITS_PER_SAMPLE = 16;
  private static final int BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8;

  private final int bufferSize;
  private final AudioRecord audioRecord;
  private Thread recordingThread;
  private boolean running = false;
  private boolean finished = false;

  public WavRecorder() throws IOException {
    this.bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    if (bufferSize == AudioRecord.ERROR_BAD_VALUE || bufferSize == AudioRecord.ERROR) {
      throw new IOException("Invalid buffer size for audio recording");
    }
    this.audioRecord = createAudioRecord(this.bufferSize * 2);

    try {
      audioRecord.startRecording();
    } catch (Exception e) {
      Log.w(TAG, e);
      audioRecord.release();
      throw new IOException(e);
    }
  }

  @Override
  public void start(ParcelFileDescriptor fileDescriptor) {
    Log.i(TAG, "Recording voice note using WavRecorder.");
    start(new ParcelFileDescriptor.AutoCloseOutputStream(fileDescriptor));
  }

  @Override
  public synchronized void stop() {
    running = false;
    if (recordingThread != null) {
      try {
        recordingThread.join(1000);
      } catch (InterruptedException e) {
        Log.w(TAG, "Interrupted while waiting for recording thread", e);
        Thread.currentThread().interrupt();
      }
    }
  }

  private void start(final OutputStream outputStream) {
    running = true;
    finished = false;
    recordingThread = new Thread(new Runnable() {
      @Override
      public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        try {
          writeWavHeaderWithPlaceholderSize(outputStream);
          
          byte[] audioData = new byte[bufferSize];
          long totalBytesRead = 0;

          while (isRunning()) {
            int bytesRead = audioRecord.read(audioData, 0, audioData.length);
            if (bytesRead > 0) {
              outputStream.write(audioData, 0, bytesRead);
              totalBytesRead += bytesRead;
              outputStream.flush(); // Flush periodically so data is available for reading
            } else if (bytesRead == AudioRecord.ERROR_INVALID_OPERATION || bytesRead == AudioRecord.ERROR_BAD_VALUE) {
              Log.w(TAG, "Error reading audio data: " + bytesRead);
              break;
            }
          }

          outputStream.flush();

        } catch (IOException e) {
          Log.w(TAG, "Error during WAV recording", e);
        } finally {
          try {
            audioRecord.stop();
          } catch (IllegalStateException ise) {
            Log.w(TAG, "audioRecord stop failed.", ise);
          }

          audioRecord.release();
          StreamUtil.close(outputStream);
          setFinished();
        }
      }
    }, "signal-WavRecorder");
    recordingThread.start();
  }

  private synchronized boolean isRunning() {
    return running;
  }

  private synchronized void setFinished() {
    finished = true;
    notifyAll();
  }

  @SuppressLint("MissingPermission")
  private AudioRecord createAudioRecord(int bufferSize) {
    return new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                           AudioFormat.CHANNEL_IN_MONO,
                           AudioFormat.ENCODING_PCM_16BIT, bufferSize);
  }


  private void writeWavHeaderWithPlaceholderSize(OutputStream outputStream) throws IOException {
    long placeholderSize = 0xFFFFFFFFL;
    long longSampleRate = SAMPLE_RATE;
    int channels = CHANNELS;
    long byteRate = SAMPLE_RATE * channels * BYTES_PER_SAMPLE;

    byte[] header = new byte[44];

    header[0] = 'R';  
    header[1] = 'I';
    header[2] = 'F';
    header[3] = 'F';
    header[4] = (byte) (placeholderSize & 0xff);
    header[5] = (byte) ((placeholderSize >> 8) & 0xff);
    header[6] = (byte) ((placeholderSize >> 16) & 0xff);
    header[7] = (byte) ((placeholderSize >> 24) & 0xff);
    header[8] = 'W';
    header[9] = 'A';
    header[10] = 'V';
    header[11] = 'E';
    header[12] = 'f';  
    header[13] = 'm';
    header[14] = 't';
    header[15] = ' ';
    header[16] = 16; 
    header[17] = 0;
    header[18] = 0;
    header[19] = 0;
    header[20] = 1;  
    header[21] = 0;
    header[22] = (byte) channels;
    header[23] = 0;
    header[24] = (byte) (longSampleRate & 0xff);
    header[25] = (byte) ((longSampleRate >> 8) & 0xff);
    header[26] = (byte) ((longSampleRate >> 16) & 0xff);
    header[27] = (byte) ((longSampleRate >> 24) & 0xff);
    header[28] = (byte) (byteRate & 0xff);
    header[29] = (byte) ((byteRate >> 8) & 0xff);
    header[30] = (byte) ((byteRate >> 16) & 0xff);
    header[31] = (byte) ((byteRate >> 24) & 0xff);
    header[32] = (byte) (channels * BYTES_PER_SAMPLE);  
    header[33] = 0;
    header[34] = BITS_PER_SAMPLE; 
    header[35] = 0;
    header[36] = 'd';
    header[37] = 'a';
    header[38] = 't';
    header[39] = 'a';
    header[40] = (byte) (placeholderSize & 0xff);
    header[41] = (byte) ((placeholderSize >> 8) & 0xff);
    header[42] = (byte) ((placeholderSize >> 16) & 0xff);
    header[43] = (byte) ((placeholderSize >> 24) & 0xff);

    outputStream.write(header);
    outputStream.flush();
  }
}

