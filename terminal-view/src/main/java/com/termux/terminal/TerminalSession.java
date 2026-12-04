package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * A terminal session coupled to a shell that runs somewhere else.
 * <p>
 * Moonlight V+ change: upstream Termux forks a local process on a pseudo-terminal. This version hands
 * all shell I/O to a {@link Transport}, which carries it to the remote host. The public surface used by
 * {@link com.termux.view.TerminalView} is unchanged.
 * <p>
 * Emulation starts when the size is first known through {@link #updateSize(int, int, int, int)}. All
 * terminal emulation and callback methods run on the main thread.
 */
public final class TerminalSession extends TerminalOutput {

    /** Carries the shell's bytes. Implementations may call {@link Sink} from any thread. */
    public interface Transport {
        /** Start the remote shell at this size and report its output to {@code sink}. */
        void start(int columns, int rows, Sink sink);

        /** Send keyboard input to the shell. Called on the main thread; must not block. */
        void write(byte[] data, int offset, int count);

        /** Tell the shell its window size changed. */
        void resize(int columns, int rows);

        /** End the remote shell. */
        void close();
    }

    /** Receives what the remote shell produces. */
    public interface Sink {
        void onOutput(byte[] data, int offset, int count);

        /** The shell exited with this code. */
        void onExit(int exitCode);

        /** The shell could not be reached any more; {@code message} is shown to the user. */
        void onFailure(String message);
    }

    private static final int MSG_NEW_INPUT = 1;
    private static final int MSG_PROCESS_EXITED = 4;
    private static final int MSG_FAILED = 5;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /** Written by the transport's threads, read by the main thread and fed to the emulator. */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);
    /** Buffer to write translate code points into utf8 before writing to the transport */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    private final Transport mTransport;
    private final Integer mTranscriptRows;

    private boolean mRunning = true;
    private int mExitStatus;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();

    public TerminalSession(Transport transport, Integer transcriptRows, TerminalSessionClient client) {
        this.mTransport = transport;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the remote shell of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            boolean changed = columns != mEmulator.mColumns || rows != mEmulator.mRows;
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            if (changed && isRunning()) mTransport.resize(columns, rows);
        }
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /**
     * Set the terminal emulator's window size and start the remote shell.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
        mTransport.start(columns, rows, new Sink() {
            @Override
            public void onOutput(byte[] data, int offset, int count) {
                byte[] chunk = data;
                if (offset != 0) {
                    chunk = new byte[count];
                    System.arraycopy(data, offset, chunk, 0, count);
                }
                if (mProcessToTerminalIOQueue.write(chunk, 0, count))
                    mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
            }

            @Override
            public void onExit(int exitCode) {
                mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_PROCESS_EXITED, exitCode));
            }

            @Override
            public void onFailure(String message) {
                mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_FAILED, message));
            }
        });
    }

    /** Write data to the shell. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (isRunning()) mTransport.write(data, offset, count);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /** End the remote shell. */
    public void finishIfRunning() {
        if (isRunning()) mTransport.close();
    }

    private void markFinished(int exitStatus) {
        synchronized (this) {
            mRunning = false;
            mExitStatus = exitStatus;
        }
        mProcessToTerminalIOQueue.close();
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return mRunning;
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    /** There is no local process. */
    public int getPid() {
        return -1;
    }

    /** The remote shell's working directory is not known. */
    public String getCwd() {
        return null;
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        final byte[] mReceiveBuffer = new byte[64 * 1024];

        MainThreadHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message msg) {
            int bytesRead;
            while (mEmulator != null && (bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false)) > 0) {
                mEmulator.append(mReceiveBuffer, bytesRead);
                notifyScreenUpdate();
            }

            if (!isRunning()) return;
            if (msg.what == MSG_PROCESS_EXITED || msg.what == MSG_FAILED) {
                String exitDescription;
                int exitCode;
                if (msg.what == MSG_PROCESS_EXITED) {
                    exitCode = (Integer) msg.obj;
                    exitDescription = "\r\n[Process completed" + (exitCode != 0 ? " (code " + exitCode + ")" : "") + "]";
                } else {
                    exitCode = -1;
                    exitDescription = "\r\n[" + msg.obj + "]";
                }
                markFinished(exitCode);

                byte[] bytesToWrite = exitDescription.getBytes(StandardCharsets.UTF_8);
                if (mEmulator != null) {
                    mEmulator.append(bytesToWrite, bytesToWrite.length);
                    notifyScreenUpdate();
                }

                mClient.onSessionFinished(TerminalSession.this);
            }
        }

    }

}
