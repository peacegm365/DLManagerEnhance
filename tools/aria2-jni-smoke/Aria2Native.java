package com.dlmanager.enhance.engine;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class Aria2Native {
    private native byte[] dispatch(byte[] request);
    private Object call(String method, JSONArray params) throws Exception {
        JSONObject request = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params);
        JSONObject response = new JSONObject(new String(dispatch(request.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
        if (response.has("error")) throw new AssertionError(method + ": " + response.get("error"));
        return response.get("result");
    }
    private void complete(String gid, File file, byte[] expected) throws Exception {
        long deadline = System.nanoTime() + 25000000000L;
        for (;;) {
            JSONObject status = (JSONObject) call("aria2.tellStatus", new JSONArray().put(gid));
            String state = status.getString("status");
            if ("complete".equals(state)) break;
            if ("error".equals(state) || "removed".equals(state) || System.nanoTime() >= deadline)
                throw new AssertionError(file.getName() + " " + state + " " + status.optString("errorMessage"));
            Thread.sleep(100);
        }
        byte[] actual = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        if (!Arrays.equals(actual, expected)) throw new AssertionError("SHA-256 mismatch: " + file);
        System.out.println("PASS: " + file.getName() + " matches source SHA-256");
    }
    public static void main(String[] args) throws Exception {
        final File work = new File(args[1]);
        System.load(args[0]);
        Aria2Native nativeEngine = new Aria2Native();
        JSONObject version = (JSONObject) nativeEngine.call("aria2.getVersion", new JSONArray());
        if (!"3.1.3".equals(version.getString("version"))) throw new AssertionError(version.toString());
        System.out.println("PASS: loaded aria2-next " + version.getString("version"));
        nativeEngine.call("aria2.changeGlobalOption", new JSONArray().put(new JSONObject().put("state-dir", new File(work, "state").getAbsolutePath())));
        byte[] expected = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Paths.get(work.getPath(), "payload.bin")));
        JSONObject http = new JSONObject().put("dir", work.getPath()).put("out", "http.bin").put("split", "4").put("max-connection-per-server", "4").put("min-split-size", "256K");
        String gid = (String) nativeEngine.call("aria2.addUri", new JSONArray().put(new JSONArray().put(args[2])).put(http));
        nativeEngine.complete(gid, new File(work, "http.bin"), expected);
        File btDir = new File(work, "bt");
        if (!btDir.mkdir()) throw new AssertionError("cannot make BT output directory");
        JSONObject bt = new JSONObject().put("dir", btDir.getPath()).put("enable-dht", "false")
            .put("bt-enable-lpd", "false").put("enable-peer-exchange", "false").put("seed-time", "0");
        String torrent = java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(Paths.get(work.getPath(), "fixture.torrent")));
        gid = (String) nativeEngine.call("aria2.addTorrent", new JSONArray().put(torrent).put(new JSONArray()).put(bt));
        nativeEngine.complete(gid, new File(btDir, "payload.bin"), expected);
    }
}
