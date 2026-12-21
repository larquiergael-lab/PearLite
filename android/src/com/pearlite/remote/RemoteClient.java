package com.pearlite.remote;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;

/**
 * HTTP/1.1 JSON client for the Pear Lite phone remote API v2
 * (docs/phone-remote.md). Every method is blocking and must be called from a
 * background thread. Nothing here throws to the caller: transport and JSON
 * problems are reported through {@link Result}. Everything except pairing is
 * encrypted by {@link SecureLink}; the "token" is its credential.
 */
final class RemoteClient {
    static final int TIMEOUT_MS = 4000;
    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    final String host;
    final int port;
    private volatile String token;
    private volatile SecureLink link;

    RemoteClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    void setToken(String token) {
        this.token = token;
        link = SecureLink.from(token);
    }

    String token() {
        return token;
    }

    String address() {
        return host + ":" + port;
    }

    static final class Result {
        final int status;
        final JSONObject json;
        final String transportError;

        private Result(int status, JSONObject json, String transportError) {
            this.status = status;
            this.json = json;
            this.transportError = transportError;
        }

        boolean transportFailed() {
            return status < 0;
        }

        boolean unauthorized() {
            return status == 401;
        }

        boolean ok() {
            return !transportFailed() && status >= 200 && status < 300 && json != null
                    && json.optBoolean("ok", false);
        }

        String errorCode() {
            return json == null ? null : json.optString("error", "");
        }
    }

    /** GET /api/info (no auth): validates an address before pairing. */
    Result info() {
        return request("GET", "/api/info", null);
    }

    /** Pairs with the PIN the PC shows. On success the JSON has the {@code token} to store. */
    Result pair(String pin, String phoneName) {
        try {
            String credential = SecureLink.pair(http(), pin, phoneName + " (Pear Lite Remote)");
            JSONObject json = new JSONObject();
            json.put("ok", true);
            json.put("token", credential);
            return new Result(200, json, null);
        } catch (SecureLink.PairingFailed e) {
            JSONObject json = new JSONObject();
            try {
                json.put("error", e.code);
            } catch (JSONException ignored) {
                // JSONObject.put of a String cannot fail.
            }
            return new Result("invalid_pin".equals(e.code) ? 401 : 403, json, null);
        } catch (Exception e) {
            return new Result(-1, null, describe(e));
        }
    }

    /** Current playback snapshot. */
    Result state() {
        return secure(put(new JSONObject(), "get", "state"));
    }

    /** Cheap liveness check. */
    Result ping() {
        return secure(put(new JSONObject(), "get", "ping"));
    }

    /** {@code arg} is ignored by commands that take none. */
    Result command(String cmd, double arg) {
        return secure(put(put(new JSONObject(), "cmd", cmd), "arg", arg));
    }

    Result command(String cmd) {
        return command(cmd, 0);
    }

    /** Open {@code videoId} on the PC at {@code atSeconds}; {@code play} = keep playing. */
    Result playVideo(String videoId, double atSeconds, boolean play) {
        double at = Double.isNaN(atSeconds) || Double.isInfinite(atSeconds) ? 0 : Math.max(0, atSeconds);
        return secure(put(put(put(put(new JSONObject(), "cmd", "play_video"), "videoId", videoId), "arg", at), "play", play));
    }

    private static JSONObject put(JSONObject json, String key, Object value) {
        try {
            return json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private Result secure(JSONObject request) {
        SecureLink current = link;
        if (current == null) {
            return new Result(401, null, null);
        }
        try {
            SecureLink.Reply reply = current.send(http(), request);
            return new Result(reply.status, reply.json, null);
        } catch (Exception e) {
            return new Result(-1, null, describe(e));
        }
    }

    private SecureLink.Http http() {
        return (method, path, body) -> {
            Result result = request(method, path, body == null ? null : body.toString());
            if (result.transportFailed()) {
                throw new java.io.IOException(result.transportError);
            }
            return new SecureLink.Reply(result.status, result.json);
        };
    }

    private Result request(String method, String path, String body) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http", host, port, path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Connection", "close");
            connection.setRequestProperty("Accept", "application/json");
            connection.setUseCaches(false);
            if (body != null) {
                byte[] bytes = body.getBytes(UTF_8);
                connection.setDoOutput(true);
                // No streaming mode: with it, a 401 reply (wrong PIN) can surface as a connection error.
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream out = connection.getOutputStream();
                try {
                    out.write(bytes);
                    out.flush();
                } finally {
                    out.close();
                }
            }
            int status = connection.getResponseCode();
            InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = readFully(input);
            JSONObject json = null;
            if (text != null) {
                String trimmed = text.trim();
                if (!trimmed.isEmpty()) {
                    try {
                        json = new JSONObject(trimmed);
                    } catch (JSONException ignored) {
                        json = null;
                    }
                }
            }
            return new Result(status, json, null);
        } catch (Exception e) {
            return new Result(-1, null, describe(e));
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect();
                } catch (Exception ignored) {
                    // nothing to clean up
                }
            }
        }
    }

    private static String readFully(InputStream input) {
        if (input == null) {
            return null;
        }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
            byte[] chunk = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(chunk)) > 0) {
                total += read;
                if (total > MAX_BODY_BYTES) {
                    break;
                }
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), UTF_8);
        } catch (Exception e) {
            return null;
        } finally {
            try {
                input.close();
            } catch (Exception ignored) {
                // nothing to clean up
            }
        }
    }

    private static String describe(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) {
            return "timed out";
        }
        if (e instanceof java.net.ConnectException) {
            return "connection refused";
        }
        if (e instanceof java.net.UnknownHostException) {
            return "unknown host";
        }
        String message = e.getMessage();
        if (message != null && !message.trim().isEmpty()) {
            return message;
        }
        return e.getClass().getSimpleName();
    }

    /** Playback snapshot from GET /api/state, parsed defensively. */
    static final class Playback {
        boolean hasTrack;
        String title = "";
        String artist = "";
        String album = "";
        String art = "";
        String videoId = "";
        boolean playing;
        double position;
        double duration;
        int volume;
        boolean muted;
        String device = "";
        String version = "";
        int api;

        static Playback empty() {
            return new Playback();
        }

        static Playback from(JSONObject json) {
            Playback state = new Playback();
            if (json == null) {
                return state;
            }
            try {
                JSONObject track = json.optJSONObject("track");
                if (track != null) {
                    state.title = string(track, "title");
                    state.artist = string(track, "artist");
                    state.album = string(track, "album");
                    state.art = string(track, "art");
                    state.videoId = string(track, "videoId");
                }
                state.hasTrack = json.optBoolean("hasTrack", false) && !state.title.isEmpty();
                state.playing = json.optBoolean("playing", false);
                state.position = finite(json.optDouble("position", 0), 0);
                state.duration = finite(json.optDouble("duration", 0), 0);
                state.volume = Ui.clampInt(json.optInt("volume", 0), 0, 100);
                state.muted = json.optBoolean("muted", false);
                state.device = string(json, "device");
                state.version = string(json, "version");
                state.api = json.optInt("api", 0);
            } catch (Exception ignored) {
                // Malformed JSON must never crash the app: fall back to an empty state.
                state.hasTrack = false;
            }
            return state;
        }

        private static String string(JSONObject json, String key) {
            try {
                String value = json.optString(key, "");
                return value == null ? "" : value;
            } catch (Exception ignored) {
                return "";
            }
        }

        private static double finite(double value, double fallback) {
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                return fallback;
            }
            return value;
        }
    }
}
