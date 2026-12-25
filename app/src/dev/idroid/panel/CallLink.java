// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.TelecomManager;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The client end of ikernel's call bridge (kernel/callbridge.h): connects over the private
 * {@code call.sock} Unix socket in the app's files directory, validates fixed 96-byte 'ICLL'
 * frames with session + monotonic sequence replay checks, forwards outgoing phone actions to
 * Android Telecom/AudioManager, and streams Android call-state updates back to iOS.
 *
 * Off until the user enables Call bridge in Settings and grants Phone/Call permissions.
 * Separate from CellularLink's read-only SIM-status 'IDCL' transport.
 */
@SuppressWarnings("deprecation")  // PhoneStateListener/setSpeakerphoneOn for API < 31
final class CallLink {
    private static final String TAG = "iDroid";
    private static final String KEY = "call-bridge";
    static final int REQUEST = 43;

    private static final int MAGIC = 0x4C4C4349;  // 'ICLL'
    private static final short VERSION = 1;
    private static final int FRAME_BYTES = 96;
    private static final int NUMBER_BYTES = 64;
    private static final int MAX_OUTBOX = 16;

    private static final int KIND_DIAL = 1;
    private static final int KIND_ANSWER = 2;
    private static final int KIND_REJECT = 3;
    private static final int KIND_HANGUP = 4;
    private static final int KIND_MUTE = 5;
    private static final int KIND_SPEAKER = 6;
    private static final int KIND_STATE = 100;

    private static final int STATE_DIALING = 2;
    private static final int STATE_RINGING = 3;
    private static final int STATE_ACTIVE = 4;
    private static final int STATE_DISCONNECTED = 6;
    private static final int STATE_FAILED = 7;

    private static final String[] PERMISSIONS = {
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.ANSWER_PHONE_CALLS,
    };

    private static CallLink instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final ArrayDeque<byte[]> outbox = new ArrayDeque<>();
    private final TelecomManager telecom;
    private final AudioManager audio;
    private final TelephonyManager telephony;

    private volatile boolean stopped;
    private Thread worker;
    private LocalSocket socket;
    private int pokeGen;

    private long activeCmdSession;
    private long lastCmdSequence;
    private long activeCallSession = 1;
    private long nextStateSequence = 1;
    private String activeNumber = "";
    private boolean callActive;
    private boolean touchedMute;
    private boolean touchedSpeaker;

    private Object api31Callback;
    private PhoneStateListener legacyListener;

    private CallLink(Context c) {
        app = c;
        telecom = app.getSystemService(TelecomManager.class);
        audio = app.getSystemService(AudioManager.class);
        telephony = app.getSystemService(TelephonyManager.class);
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "call.sock");
    }

    static boolean supported(Context c) {
        return Device.current(c) == Device.PHONE
                && c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY);
    }

    static boolean optedIn(Context c) {
        return supported(c) && c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    static boolean granted(Context c) {
        for (String perm : PERMISSIONS) {
            if (c.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    static String[] missingPermissions(Context c) {
        List<String> missing = new ArrayList<>();
        for (String perm : PERMISSIONS) {
            if (c.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm);
        }
        return missing.toArray(new String[0]);
    }

    static void toggle(Activity a, boolean on) {
        if (on && !granted(a)) {
            a.requestPermissions(missingPermissions(a), REQUEST);
            return;
        }
        a.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply();
        if (!on) stop();
    }

    static synchronized void start(Context c) {
        if (!optedIn(c)) {
            stop();
            return;
        }
        if (!granted(c)) {
            stop();
            return;
        }
        if (instance != null) return;
        CallLink link = new CallLink(c.getApplicationContext());
        instance = link;
        link.begin();
    }

    static void poke() {
        CallLink link;
        synchronized (CallLink.class) {
            link = instance;
        }
        if (link == null) return;
        synchronized (link.lock) {
            link.pokeGen++;
            link.lock.notifyAll();
        }
    }

    static synchronized void stop() {
        CallLink link = instance;
        instance = null;
        if (link == null) return;
        link.shutdown();
    }

    private void begin() {
        registerCallStateListener();
        Thread t = new Thread(this::run, "call-link");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private void shutdown() {
        stopped = true;
        unregisterCallStateListener();
        LocalSocket s;
        Thread t;
        synchronized (lock) {
            s = socket;
            socket = null;
            t = worker;
            outbox.clear();
            lock.notifyAll();
        }
        if (t != null) t.interrupt();
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void registerCallStateListener() {
        if (telephony == null) return;
        if (app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                api31Callback = Api31.register(telephony, main::post, this::onCallStateChanged);
            } else {
                legacyListener = new PhoneStateListener() {
                    @Override
                    public void onCallStateChanged(int state, String phoneNumber) {
                        CallLink.this.onCallStateChanged(state);
                    }
                };
                telephony.listen(legacyListener, PhoneStateListener.LISTEN_CALL_STATE);
            }
        } catch (SecurityException | RuntimeException e) {
            Log.w(TAG, "call link: cannot listen to call state", e);
        }
    }

    private void unregisterCallStateListener() {
        if (telephony == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31 && api31Callback != null) {
                Api31.unregister(telephony, api31Callback);
                api31Callback = null;
            }
            if (legacyListener != null) {
                telephony.listen(legacyListener, PhoneStateListener.LISTEN_NONE);
                legacyListener = null;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void onCallStateChanged(int state) {
        if (stopped) return;
        int emitState = 0;
        boolean resetAudio = false;
        synchronized (lock) {
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                callActive = true;
                emitState = STATE_RINGING;
            } else if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                callActive = true;
                emitState = STATE_ACTIVE;
            } else if (state == TelephonyManager.CALL_STATE_IDLE) {
                if (callActive) {
                    callActive = false;
                    emitState = STATE_DISCONNECTED;
                    resetAudio = touchedMute || touchedSpeaker;
                    touchedMute = false;
                    touchedSpeaker = false;
                }
            }
        }
        if (resetAudio) restoreAudio();
        if (emitState != 0) enqueueState(emitState);
    }

    private void run() {
        int attempt = 0;
        while (!stopped) {
            LocalSocket s;
            byte[] frame = null;
            int seenPoke;
            synchronized (lock) {
                seenPoke = pokeGen;
                s = socket;
                if (s != null) frame = outbox.pollFirst();
            }
            if (s == null) {
                try {
                    s = connect();
                    attempt = 0;
                } catch (IOException e) {
                    long delayMs = BootWait.retryDelayMs(attempt++, 1000);
                    long deadline = System.nanoTime() + delayMs * 1_000_000L;
                    synchronized (lock) {
                        while (!stopped && pokeGen == seenPoke) {
                            long leftNs = deadline - System.nanoTime();
                            if (leftNs <= 0) break;
                            try {
                                lock.wait(leftNs / 1_000_000L, (int) (leftNs % 1_000_000L));
                            } catch (InterruptedException ignored) {
                                if (stopped) return;
                            }
                        }
                        if (pokeGen != seenPoke) attempt = 0;
                    }
                    continue;
                }
            }
            if (frame == null) {
                synchronized (lock) {
                    while (!stopped && socket == s && outbox.isEmpty()) {
                        try {
                            lock.wait();
                        } catch (InterruptedException ignored) {
                            if (stopped) return;
                        }
                    }
                    if (stopped) return;
                    frame = outbox.pollFirst();
                }
                if (frame == null) continue;
            }
            try {
                OutputStream out = s.getOutputStream();
                out.write(frame);
                out.flush();
            } catch (IOException e) {
                lost(s);
            }
        }
    }

    private LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected call socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        synchronized (lock) {
            if (stopped) {
                s.close();
                throw new IOException("call link stopped");
            }
            socket = s;
            lock.notifyAll();
        }
        Thread rx = new Thread(() -> readLoop(s), "call-link-rx");
        rx.setDaemon(true);
        rx.start();
        return s;
    }

    private void readLoop(LocalSocket s) {
        byte[] pkt = new byte[FRAME_BYTES];
        try {
            InputStream in = new LocalSocketInput(s.getInputStream());
            while (!stopped) {
                int have = 0;
                while (have < pkt.length) {
                    int n = in.read(pkt, have, pkt.length - have);
                    if (n < 0) return;
                    have += n;
                }
                handleFrame(pkt);
            }
        } catch (IOException ignored) {
        } finally {
            lost(s);
        }
    }

    private void handleFrame(byte[] pkt) {
        ByteBuffer b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN);
        int magic = b.getInt();
        short version = b.getShort();
        int kind = b.getShort() & 0xFFFF;
        long session = b.getLong();
        long sequence = b.getLong();
        byte[] rawNum = new byte[NUMBER_BYTES];
        b.get(rawNum);
        b.getShort();  // state (unused in commands)
        int flags = b.getShort() & 0xFFFF;
        int reserved = b.getInt();

        if (magic != MAGIC || version != VERSION || session == 0 || sequence == 0 || reserved != 0) {
            Log.w(TAG, "call link: dropping invalid frame header");
            return;
        }
        synchronized (lock) {
            if (session == activeCmdSession && Long.compareUnsigned(sequence, lastCmdSequence) <= 0) {
                Log.w(TAG, "call link: dropping replayed command seq=" + sequence);
                return;
            }
            activeCmdSession = session;
            lastCmdSequence = sequence;
            activeCallSession = session;
        }

        String number = decodeNumber(rawNum);
        if (number == null) {
            Log.w(TAG, "call link: dropping frame with invalid number bytes");
            return;
        }
        switch (kind) {
            case KIND_DIAL:
                placeCall(number);
                break;
            case KIND_ANSWER:
                answerCall();
                break;
            case KIND_REJECT:
            case KIND_HANGUP:
                endCall();
                break;
            case KIND_MUTE:
                setMute((flags & 1) != 0);
                break;
            case KIND_SPEAKER:
                setSpeaker((flags & 1) != 0);
                break;
            default:
                Log.w(TAG, "call link: ignoring unknown kind=" + kind);
                break;
        }
    }

    private void placeCall(String number) {
        if (number.isEmpty() || telecom == null
                || app.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            enqueueState(STATE_FAILED);
            return;
        }
        synchronized (lock) {
            activeNumber = number;
            callActive = true;
        }
        enqueueState(STATE_DIALING);
        try {
            Uri uri = Uri.fromParts("tel", number, null);
            Bundle extras = new Bundle();
            extras.putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false);
            telecom.placeCall(uri, extras);
        } catch (SecurityException | RuntimeException e) {
            Log.w(TAG, "call link: placeCall failed", e);
            synchronized (lock) {
                callActive = false;
            }
            enqueueState(STATE_FAILED);
        }
    }

    private void answerCall() {
        if (telecom == null
                || app.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            telecom.acceptRingingCall();
        } catch (SecurityException | RuntimeException e) {
            Log.w(TAG, "call link: acceptRingingCall failed", e);
        }
    }

    private void endCall() {
        boolean ended = false;
        if (telecom != null && Build.VERSION.SDK_INT >= 28
                && app.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
            try {
                ended = Api28.endCall(telecom);
            } catch (SecurityException | RuntimeException e) {
                Log.w(TAG, "call link: endCall failed", e);
            }
        }
        if (!ended) {
            boolean resetAudio;
            synchronized (lock) {
                callActive = false;
                resetAudio = touchedMute || touchedSpeaker;
                touchedMute = false;
                touchedSpeaker = false;
            }
            if (resetAudio) restoreAudio();
            enqueueState(STATE_DISCONNECTED);
        }
    }

    private void setMute(boolean muted) {
        if (audio == null) return;
        try {
            audio.setMicrophoneMute(muted);
            synchronized (lock) {
                touchedMute = muted;
            }
        } catch (SecurityException | RuntimeException e) {
            Log.w(TAG, "call link: setMicrophoneMute failed", e);
        }
    }

    private void setSpeaker(boolean speaker) {
        if (audio == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Api31.setSpeaker(audio, speaker);
            } else {
                audio.setSpeakerphoneOn(speaker);
            }
            synchronized (lock) {
                touchedSpeaker = speaker;
            }
        } catch (SecurityException | RuntimeException e) {
            Log.w(TAG, "call link: setSpeaker failed", e);
        }
    }

    private void restoreAudio() {
        if (audio == null) return;
        try {
            audio.setMicrophoneMute(false);
            if (Build.VERSION.SDK_INT >= 31) {
                Api31.setSpeaker(audio, false);
            } else {
                audio.setSpeakerphoneOn(false);
            }
        } catch (SecurityException | RuntimeException ignored) {
        }
    }

    private void enqueueState(int state) {
        byte[] pkt;
        synchronized (lock) {
            long session = activeCallSession != 0 ? activeCallSession : 1;
            long seq = nextStateSequence++;
            if (seq == 0) seq = nextStateSequence++;
            pkt = encodeState(session, seq, activeNumber, state);
            if (outbox.size() >= MAX_OUTBOX) outbox.pollFirst();
            outbox.addLast(pkt);
            lock.notifyAll();
        }
    }

    private static byte[] encodeState(long session, long seq, String number, int state) {
        ByteBuffer b = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putShort(VERSION);
        b.putShort((short) KIND_STATE);
        b.putLong(session);
        b.putLong(seq);
        byte[] num = number == null ? new byte[0] : number.getBytes(StandardCharsets.US_ASCII);
        int len = Math.min(num.length, NUMBER_BYTES - 1);
        b.put(num, 0, len);
        for (int i = len; i < NUMBER_BYTES; i++) b.put((byte) 0);
        b.putShort((short) state);
        b.putShort((short) 0);
        b.putInt(0);
        return b.array();
    }

    private static String decodeNumber(byte[] raw) {
        int end = -1;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == 0) {
                end = i;
                break;
            }
        }
        if (end < 0) return null;
        for (int i = 0; i < end; i++) {
            byte c = raw[i];
            boolean ok = (c >= '0' && c <= '9') || c == '+' || c == '*' || c == '#' || c == ',' || c == ';';
            if (!ok) return null;
        }
        return new String(raw, 0, end, StandardCharsets.US_ASCII);
    }

    private void lost(LocalSocket s) {
        synchronized (lock) {
            if (socket == s) {
                socket = null;
                lock.notifyAll();
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    @TargetApi(28)
    private static final class Api28 {
        static boolean endCall(TelecomManager tm) {
            return tm.endCall();
        }
    }

    @TargetApi(31)
    private static final class Api31 {
        interface IntSink {
            void accept(int state);
        }

        private static final class Listener extends TelephonyCallback implements TelephonyCallback.CallStateListener {
            private final IntSink sink;

            Listener(IntSink sink) {
                this.sink = sink;
            }

            @Override
            public void onCallStateChanged(int state) {
                sink.accept(state);
            }
        }

        static Object register(TelephonyManager tm, java.util.concurrent.Executor executor, IntSink sink) {
            Listener listener = new Listener(sink);
            tm.registerTelephonyCallback(executor, listener);
            return listener;
        }

        static void unregister(TelephonyManager tm, Object callback) {
            tm.unregisterTelephonyCallback((TelephonyCallback) callback);
        }

        static void setSpeaker(AudioManager am, boolean speaker) {
            int want = speaker ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
            for (AudioDeviceInfo dev : am.getAvailableCommunicationDevices()) {
                if (dev.getType() == want) {
                    am.setCommunicationDevice(dev);
                    return;
                }
            }
            if (!speaker) am.clearCommunicationDevice();
        }
    }
}
