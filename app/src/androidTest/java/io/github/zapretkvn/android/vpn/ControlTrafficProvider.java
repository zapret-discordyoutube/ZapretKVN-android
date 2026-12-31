package io.github.zapretkvn.android.vpn;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

public final class ControlTrafficProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.zapretkvn.android.debug.test.traffic";
    public static final String METHOD_TCP = "tcp";
    public static final String METHOD_TCP_ECHO = "tcp-echo";
    public static final String METHOD_TCP_BULK = "tcp-bulk";
    public static final String METHOD_UDP_ECHO = "udp-echo";
    public static final String METHOD_HTTPS = "https-generate-204";
    /** «URL MILLIS»: a download that goes on slowly (about 200 KB/s) for so long; RESULT_BYTES tells how much came. */
    public static final String METHOD_DOWNLOAD = "download";
    public static final String RESULT_BYTES = "bytes";
    /** RESULT_BYTES of every download so far, also of one that still goes on. */
    public static final String METHOD_DOWNLOADED = "downloaded";
    private static final java.util.concurrent.atomic.AtomicLong DOWNLOADED = new java.util.concurrent.atomic.AtomicLong();
    /**
     * «HOST PORT SOCKETS GAP»: a real STUN request from so many fresh sockets, one every GAP ms; RESULT_VALUES tells for each how many milliseconds
     * passed until the answer (positive), until the refusal (negative) or 99999 when nothing came within two seconds. RESULT_ADDRESS: the address the
     * other side saw.
     */
    public static final String METHOD_STUN = "stun";
    public static final String RESULT_VALUES = "values";
    public static final String RESULT_ADDRESS = "seen-address";
    public static final String METHOD_REVOKE_START = "revoke-start";
    public static final String METHOD_REVOKE_STOP = "revoke-stop";
    public static final String RESULT_UID = "uid";
    public static final String RESULT_SUCCESS = "success";
    public static final String RESULT_ERROR = "error";
    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_SIZE = "size";
    public static final String EXTRA_VALUE = "value";
    public static final String EXTRA_REPEAT = "repeat";
    public static final String EXTRA_BYTES = "bytes";
    public static final String EXTRA_CHUNK_BYTES = "chunk-bytes";
    public static final String CLOUDFLARE_IPV4 = "1.1.1.1";
    public static final int HTTPS_PORT = 443;
    public static final int TIMEOUT_MILLIS = 8_000;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        result.putInt(RESULT_UID, Process.myUid());
        try {
            switch (method) {
                case METHOD_TCP:
                    tcpProbe();
                    break;
                case METHOD_TCP_ECHO:
                    tcpEcho(requireExtras(extras));
                    break;
                case METHOD_TCP_BULK:
                    tcpBulk(arg, extras);
                    break;
                case METHOD_UDP_ECHO:
                    udpEcho(requireExtras(extras));
                    break;
                case METHOD_HTTPS:
                    httpsGenerate204(arg);
                    break;
                case METHOD_DOWNLOAD:
                    result.putLong(RESULT_BYTES, download(arg));
                    break;
                case METHOD_DOWNLOADED:
                    result.putLong(RESULT_BYTES, DOWNLOADED.get());
                    break;
                case METHOD_STUN:
                    stun(arg.split(" "), result);
                    break;
                case METHOD_REVOKE_START:
                    providerContext().startForegroundService(
                            new Intent(providerContext(), RevokingTestVpnService.class));
                    break;
                case METHOD_REVOKE_STOP:
                    providerContext().startService(
                            new Intent(providerContext(), RevokingTestVpnService.class)
                                    .setAction(RevokingTestVpnService.ACTION_STOP));
                    break;
                default:
                    throw new IllegalArgumentException("Unknown method: " + method);
            }
            result.putBoolean(RESULT_SUCCESS, true);
        } catch (Throwable error) {
            String message = error.getMessage();
            StringBuilder causes = new StringBuilder(message != null ? message : error.getClass().getSimpleName());
            for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) causes.append(" <- ").append(cause.getClass().getSimpleName()).append(' ').append(cause.getMessage());
            for (Throwable other : error.getSuppressed()) causes.append(" + ").append(other);
            result.putString(RESULT_ERROR, causes.toString());
        }
        return result;
    }

    private void tcpEcho(Bundle extras) throws Exception {
        tcpEcho(extras, destination(extras));
    }

    private void tcpEcho(Bundle extras, InetSocketAddress destination) throws Exception {
        byte[] payload = payload(extras);
        try (Socket socket = new Socket()) {
            socket.connect(destination, TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(payload.length);
            output.write(payload);
            output.flush();
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int length = input.readInt();
            if (length != payload.length) throw new IllegalStateException("Unexpected TCP echo size: " + length);
            byte[] received = new byte[length];
            input.readFully(received);
            if (!Arrays.equals(payload, received)) throw new IllegalStateException("TCP echo mismatch");
        }
    }

    private void udpEcho(Bundle extras) throws Exception {
        byte[] payload = payload(extras);
        int repeat = extras.getInt(EXTRA_REPEAT, 1);
        if (repeat < 1 || repeat > 128) throw new IllegalArgumentException("Invalid UDP repeat count");
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            InetSocketAddress destination = destination(extras);
            for (int index = 0; index < repeat; index++) {
                socket.send(new DatagramPacket(payload, payload.length, destination));
                DatagramPacket response = new DatagramPacket(new byte[payload.length + 1], payload.length + 1);
                socket.receive(response);
                byte[] received = Arrays.copyOf(response.getData(), response.getLength());
                if (!Arrays.equals(payload, received)) throw new IllegalStateException("UDP echo mismatch");
            }
        }
    }

    private void tcpBulk(Bundle extras) throws Exception {
        int totalBytes = extras.getInt(EXTRA_BYTES);
        int chunkBytes = extras.getInt(EXTRA_CHUNK_BYTES);
        if (totalBytes <= 0 || totalBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid total byte count");
        }
        if (chunkBytes < 1024 || chunkBytes > 64 * 1024) {
            throw new IllegalArgumentException("Invalid chunk size");
        }
        byte[] payload = new byte[chunkBytes];
        byte[] received = new byte[chunkBytes];
        Arrays.fill(payload, (byte) 0x5a);
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(destination(extras), TIMEOUT_MILLIS);
            socket.setSoTimeout(30_000);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int remaining = totalBytes;
            while (remaining > 0) {
                int count = Math.min(remaining, chunkBytes);
                output.write(payload, 0, count);
                output.flush();
                input.readFully(received, 0, count);
                for (int index = 0; index < count; index++) {
                    if (received[index] != payload[index]) throw new IllegalStateException("Bulk echo mismatch");
                }
                remaining -= count;
            }
        }
    }

    private void tcpBulk(String arg, Bundle extras) throws Exception {
        if (arg == null || arg.isEmpty()) {
            tcpBulk(requireExtras(extras));
            return;
        }
        String[] fields = arg.split(",", -1);
        if (fields.length != 4) throw new IllegalArgumentException("Invalid bulk argument");
        Bundle normalized = new Bundle();
        normalized.putString(EXTRA_ADDRESS, fields[0]);
        normalized.putInt(EXTRA_PORT, Integer.parseInt(fields[1]));
        normalized.putInt(EXTRA_BYTES, Integer.parseInt(fields[2]));
        normalized.putInt(EXTRA_CHUNK_BYTES, Integer.parseInt(fields[3]));
        tcpBulk(normalized);
    }

    private Bundle requireExtras(Bundle extras) {
        if (extras == null) throw new IllegalArgumentException("Missing echo arguments");
        return extras;
    }

    private InetSocketAddress destination(Bundle extras) throws Exception {
        String address = extras.getString(EXTRA_ADDRESS);
        int port = extras.getInt(EXTRA_PORT);
        if (address == null || port <= 0 || port > 65535) throw new IllegalArgumentException("Invalid destination");
        return new InetSocketAddress(InetAddress.getByName(address), port);
    }

    private byte[] payload(Bundle extras) {
        int size = extras.getInt(EXTRA_SIZE);
        if (size <= 0 || size > 32 * 1024) throw new IllegalArgumentException("Invalid payload size");
        byte[] payload = new byte[size];
        Arrays.fill(payload, (byte) extras.getInt(EXTRA_VALUE));
        return payload;
    }

    private void tcpProbe() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(
                new InetSocketAddress(InetAddress.getByName(CLOUDFLARE_IPV4), HTTPS_PORT),
                TIMEOUT_MILLIS);
            try {
                socket.getOutputStream().write(new byte[4096]);
                socket.getOutputStream().flush();
            } catch (java.io.IOException ignored) {
                // A successful TCP connect is sufficient for the direct-path assertion.
            }
        }
    }

    /** Real DNS, TLS and HTTP from the independently selected test-APK UID. */
    private void httpsGenerate204(String arg) throws Exception {
        // «URL MILLIS» for another page or a more patient program; one request, nothing is repeated.
        String[] fields = arg == null || arg.isEmpty() ? new String[0] : arg.split(" ");
        int patience = fields.length > 1 ? Integer.parseInt(fields[1]) : TIMEOUT_MILLIS;
        HttpURLConnection connection = (HttpURLConnection) new URL(
                fields.length > 0 ? fields[0] : "https://cp.cloudflare.com/generate_204").openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(patience);
        connection.setReadTimeout(patience);
        connection.setRequestProperty("Connection", "close");
        try {
            int status = connection.getResponseCode();
            if (status != 204) throw new IllegalStateException("Unexpected HTTPS status: " + status);
        } finally {
            connection.disconnect();
        }
    }

    private long download(String arg) throws Exception {
        String[] fields = arg.split(" ");
        long until = System.currentTimeMillis() + Long.parseLong(fields[1]);
        HttpURLConnection connection = (HttpURLConnection) new URL(fields[0]).openConnection();
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(60_000);
        long total = 0;
        try (java.io.InputStream input = connection.getInputStream()) {
            byte[] buffer = new byte[32 * 1024];
            int count;
            while (System.currentTimeMillis() < until && (count = input.read(buffer)) > 0) {
                total += count;
                DOWNLOADED.addAndGet(count);
                Thread.sleep(Math.max(1, count / 200));
            }
        } finally {
            connection.disconnect();
        }
        return total;
    }

    private void stun(String[] fields, Bundle result) throws Exception {
        InetSocketAddress server = new InetSocketAddress(java.net.Inet4Address.getByName(fields[0]), Integer.parseInt(fields[1]));
        int[] values = new int[Integer.parseInt(fields[2])];
        java.security.SecureRandom random = new java.security.SecureRandom();
        for (int index = 0; index < values.length; index++) {
            byte[] request = new byte[20];
            random.nextBytes(request);
            System.arraycopy(new byte[] {0, 1, 0, 0, 0x21, 0x12, (byte) 0xa4, 0x42}, 0, request, 0, 8);
            long began = System.nanoTime();
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.connect(server);
                socket.setSoTimeout(2_000);
                socket.send(new DatagramPacket(request, request.length));
                byte[] answer = new byte[256];
                DatagramPacket packet = new DatagramPacket(answer, answer.length);
                socket.receive(packet);
                values[index] = 1 + (int) ((System.nanoTime() - began) / 1_000_000);
                for (int at = 20; at + 12 <= packet.getLength(); at += 4 + (((answer[at + 2] & 255) << 8 | answer[at + 3] & 255) + 3) / 4 * 4) {
                    if (answer[at] == 0 && answer[at + 1] == 0x20 && answer[at + 5] == 1) {
                        byte[] address = Arrays.copyOfRange(answer, at + 8, at + 12);
                        for (int octet = 0; octet < 4; octet++) address[octet] ^= request[4 + octet];
                        result.putString(RESULT_ADDRESS, InetAddress.getByAddress(address).getHostAddress());
                    }
                }
            } catch (java.net.SocketTimeoutException silence) {
                values[index] = 99_999;
            } catch (java.net.PortUnreachableException refusal) {
                values[index] = -1 - (int) ((System.nanoTime() - began) / 1_000_000);
            }
            Thread.sleep(Long.parseLong(fields[3]));
        }
        result.putIntArray(RESULT_VALUES, values);
    }

    private android.content.Context providerContext() {
        android.content.Context context = getContext();
        if (context == null) throw new IllegalStateException("Provider context is unavailable");
        return context;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
