package local.visor.videoswitch;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class GlassesTone implements AutoCloseable {
    private static final int RATE = 48000;
    private static final int PREROLL_MS = 260;
    private final Context context;
    private final Handler handler;
    private AudioTrack playing;

    GlassesTone(Context context, Handler handler) {
        this.context = context;
        this.handler = handler;
    }

    void play(boolean high, Runnable fallback) {
        close();
        try {
            AudioDeviceInfo output = findGlasses();
            if (output == null) {
                Log.w(SwitchService.TAG, "tone: no glasses audio output found");
                fallback.run();
                return;
            }
            short[] pcm = samples(high);
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length * Short.BYTES)
                    .build();
            playing = track;
            if (!track.setPreferredDevice(output) || track.write(pcm, 0, pcm.length) != pcm.length) {
                close();
                fallback.run();
                return;
            }
            track.setVolume(0f);
            track.play();
            confirmRoute(track, output.getId(), SystemClock.elapsedRealtime() + PREROLL_MS - 35, fallback);
            handler.postDelayed(() -> {
                if (playing == track) close();
            }, pcm.length * 1000L / RATE + 180);
        } catch (RuntimeException error) {
            Log.w(SwitchService.TAG, "tone failed", error);
            close();
            fallback.run();
        }
    }

    private AudioDeviceInfo findGlasses() {
        Set<String> addresses = new HashSet<>();
        var adapter = context.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter != null) {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                if (glassesName(device.getName())) addresses.add(device.getAddress());
            }
        }
        for (AudioDeviceInfo device : context.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if ((type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    && (addresses.contains(device.getAddress()) || glassesName(device.getProductName().toString()))) {
                return device;
            }
        }
        return null;
    }

    private static boolean glassesName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lower.contains("ray-ban") || lower.contains("ray ban") || lower.contains("scriber")
                || lower.startsWith("rb meta") || lower.contains("meta");
    }

    private void confirmRoute(AudioTrack track, int output, long deadline, Runnable fallback) {
        if (playing != track) return;
        AudioDeviceInfo routed = track.getRoutedDevice();
        if (routed != null && routed.getId() == output) {
            Log.i(SwitchService.TAG, "tone: playing on " + routed.getProductName() + " type=" + routed.getType());
            track.setVolume(1f);
        } else if (SystemClock.elapsedRealtime() < deadline) {
            handler.postDelayed(() -> confirmRoute(track, output, deadline, fallback), 25);
        } else {
            Log.w(SwitchService.TAG, "tone: route not confirmed, routed=" + (routed == null ? "none" : routed.getProductName() + " type=" + routed.getType()));
            close();
            fallback.run();
        }
    }

    private static short[] samples(boolean high) {
        int beep = RATE * 90 / 1000;
        int gap = RATE * 65 / 1000;
        int start = RATE * PREROLL_MS / 1000;
        int tail = RATE * 125 / 1000;
        short[] pcm = new short[start + (high ? beep * 2 + gap : beep) + tail];
        addBeep(pcm, start, beep, high ? 880 : 440);
        if (high) addBeep(pcm, start + beep + gap, beep, 880);
        return pcm;
    }

    private static void addBeep(short[] pcm, int start, int length, int frequency) {
        int edge = RATE / 100;
        for (int i = 0; i < length; i++) {
            double envelope = Math.min(1, Math.min(i, length - 1 - i) / (double) edge);
            pcm[start + i] = (short) (6000 * envelope * Math.sin(2 * Math.PI * frequency * i / RATE));
        }
    }

    @Override public void close() {
        if (playing == null) return;
        playing.release();
        playing = null;
    }
}
