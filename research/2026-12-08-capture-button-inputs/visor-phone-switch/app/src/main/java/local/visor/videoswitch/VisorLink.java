package local.visor.videoswitch;

import android.util.Base64;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

final class VisorLink extends WebSocketListener implements AutoCloseable {
    private static final String LOCAL_VISOR = "ws://127.0.0.1:7333/rpc";
    private final SwitchService listener;
    private final AtomicLong ids = new AtomicLong();
    private final ConcurrentHashMap<Long, CompletableFuture<JSONObject>> calls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> subscriptions = new ConcurrentHashMap<>();
    private volatile WebSocket socket;
    private boolean assistantActive;
    private int lastAttention = 1;
    private long lastWake;

    VisorLink(SwitchService listener) {
        this.listener = listener;
    }

    void connect(OkHttpClient client, String token) {
        socket = client.newWebSocket(new Request.Builder().url(LOCAL_VISOR)
                .header("Authorization", "Bearer " + token).build(), this);
    }

    @Override public void onOpen(WebSocket socket, Response response) {
        listener.ready(this);
    }

    JSONObject call(String method, JSONObject params) throws Exception {
        long id = ids.incrementAndGet();
        CompletableFuture<JSONObject> response = new CompletableFuture<>();
        calls.put(id, response);
        if (method.equals("kit.subscribe")) subscriptions.put(id, params.optString("topic"));
        try {
            if (!socket.send(json("jsonrpc", "2.0", "id", id, "method", method, "params", params).toString())) {
                throw new IOException("Visor disconnected.");
            }
            JSONObject message = response.get(4, TimeUnit.SECONDS);
            JSONObject error = message.optJSONObject("error");
            if (error != null) throw new IOException(failureCode(error));
            JSONObject result = message.optJSONObject("result");
            return result == null ? new JSONObject() : result;
        } catch (Exception error) {
            subscriptions.remove(id);
            throw error;
        } finally {
            calls.remove(id);
        }
    }

    @Override public void onMessage(WebSocket socket, String text) {
        try {
            JSONObject message = new JSONObject(text);
            if (message.has("id")) {
                CompletableFuture<JSONObject> waiting = calls.get(message.optLong("id"));
                if (waiting != null) waiting.complete(message);
                return;
            }
            JSONObject params = message.optJSONObject("params");
            if (params == null) return;
            switch (message.optString("method")) {
                case "kit.event" -> {
                    JSONObject event = params.optJSONObject("event");
                    if (event == null) return;
                    if (event.has("link")) listener.glassesLink(this, event.optString("link"));
                    if (SwitchService.RESOLUTION.equals(event.optString("key"))) listener.profileChanged(this, event);
                    if (event.optInt("service") == 28 && event.optInt("type") == 2037) {
                        int attention = attention(event.optString("payload"));
                        if (attention < 1 || attention > 6) return;
                        // Each Action Button press emits a fresh 3, even inside an open assistant session.
                        long now = android.os.SystemClock.elapsedRealtime();
                        boolean wake = ((attention == 3 && lastAttention != 3) || (!assistantActive && attention == 2))
                                && now - lastWake > 800;
                        Log.i(SwitchService.TAG, "attention=" + attention + " wasActive=" + assistantActive + " wake=" + wake);
                        if (wake) lastWake = now;
                        lastAttention = attention;
                        assistantActive = attention != 1;
                        if (wake) listener.wake(this);
                    }
                }
                case "kit.ended" -> {
                    String subscription = subscriptions.remove(params.optLong("subscription"));
                    if ("raw.messages".equals(subscription)) {
                        listener.assistantUnavailable(this);
                        return;
                    }
                    JSONObject failure = params.optJSONObject("failure");
                    listener.disconnected(this, failure == null ? "Visor ended the subscription." : failureCode(failure));
                }
                default -> { }
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // Discard an incomplete status message and keep listening.
        }
    }

    @Override public void onFailure(WebSocket socket, Throwable error, Response response) {
        failPending();
        listener.disconnected(this, response != null && response.code() == 401
                ? "Visor rejected the program token." : "Waiting for Visor on this phone…");
    }

    @Override public void onClosed(WebSocket socket, int code, String reason) {
        failPending();
        listener.disconnected(this, "Visor disconnected.");
    }

    @Override public void onClosing(WebSocket socket, int code, String reason) {
        socket.close(1000, null);
    }

    @Override public void close() {
        if (socket != null) socket.cancel();
        failPending();
    }

    private void failPending() {
        for (CompletableFuture<JSONObject> call : calls.values()) {
            call.completeExceptionally(new IOException("Visor disconnected."));
        }
    }

    static JSONObject json(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int index = 0; index < fields.length; index += 2) {
                result.put((String) fields[index], fields[index + 1]);
            }
            return result;
        } catch (JSONException error) {
            throw new IllegalArgumentException(error);
        }
    }

    private static String failureCode(JSONObject failure) {
        JSONObject data = failure.optJSONObject("data");
        return (data == null ? failure : data).optString("code", "Visor request failed.");
    }

    static int attention(String encoded) {
        // The only protocol fields used are DeviceState.assistant_attention and its state enum.
        byte[] outer = Base64.decode(encoded, Base64.DEFAULT);
        byte[] inner = scan(outer, 31, 2).bytes;
        return inner == null ? 0 : (int) scan(inner, 1, 0).number;
    }

    private record Field(long number, byte[] bytes) { }

    private static Field scan(byte[] data, int wanted, int encoding) {
        int[] cursor = {0};
        while (cursor[0] < data.length) {
            long tag = varint(data, cursor);
            long number = tag >> 3;
            int kind = (int) (tag & 7);
            if (kind == 0) {
                long value = varint(data, cursor);
                if (number == wanted && kind == encoding) return new Field(value, null);
                continue;
            }
            long length = switch (kind) {
                case 1 -> 8;
                case 2 -> varint(data, cursor);
                case 5 -> 4;
                default -> throw new IllegalArgumentException("Unsupported status field");
            };
            if (length < 0 || length > data.length - cursor[0]) {
                throw new IllegalArgumentException("Incomplete status field");
            }
            int end = cursor[0] + (int) length;
            if (number == wanted && kind == encoding) {
                return new Field(0, Arrays.copyOfRange(data, cursor[0], end));
            }
            cursor[0] = end;
        }
        return new Field(0, null);
    }

    private static long varint(byte[] data, int[] cursor) {
        long value = 0;
        for (int shift = 0; shift < 64 && cursor[0] < data.length; shift += 7) {
            int next = data[cursor[0]++] & 0xff;
            value |= (long) (next & 0x7f) << shift;
            if (next < 0x80) return value;
        }
        throw new IllegalArgumentException("Invalid status value");
    }
}
