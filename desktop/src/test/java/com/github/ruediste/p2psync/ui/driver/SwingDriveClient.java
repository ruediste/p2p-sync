package com.github.ruediste.p2psync.ui.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.awt.Toolkit;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;

/**
 * Drives the UI in tests using a {@link SwingDriveServer}. Components are
 * selected by their name. All actions fail if the server reports an error.
 */
public final class SwingDriveClient {
    private final HttpClient http = HttpClient.newHttpClient();
    private final String url;

    public SwingDriveClient(int port) {
        url = "http://127.0.0.1:" + port;
    }

    /** Skips the test if no window can be shown. */
    public static void assumeDisplayAvailable() {
        try {
            Toolkit.getDefaultToolkit().getScreenSize();
        } catch (RuntimeException | Error e) {
            Assumptions.assumeTrue(false, "No display available: " + e);
        }
    }

    public record Response(int status, Map<String, Object> body) {
        /** The dialog opened by an action, or {@code null}. */
        @SuppressWarnings("unchecked")
        public Map<String, Object> dialog() {
            return (Map<String, Object>) body.get("dialog");
        }
    }

    /** Sends a request without checking the response. */
    public Response send(String method, String path, Map<String, ?> body) {
        var request = HttpRequest.newBuilder(URI.create(url + path)).header("Content-Type", "application/json")
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(Json.write(body)))
                .build();
        try {
            var response = http.send(request, BodyHandlers.ofString());
            return new Response(response.statusCode(), Json.object(Json.parse(response.body())));
        } catch (IOException e) {
            throw new IllegalStateException(method + " " + path + " failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Response post(String path, Map<String, ?> body) {
        Response response = send("POST", path, body);
        assertEquals(200, response.status, () -> path + " " + body + ": " + response.body);
        return response;
    }

    private static Map<String, Object> named(String name) {
        return new HashMap<>(Map.of("selector", Map.of("name", name, "showing", true)));
    }

    public Response click(String name) {
        return post("/ui/click", named(name));
    }

    /** Clicks the button with exactly the given text, usually in a dialog. */
    public Response clickText(String text) {
        return post("/ui/click", Map.of("selector", Map.of("exactText", text, "showing", true)));
    }

    public Response type(String name, String value) {
        var body = named(name);
        body.put("value", value);
        return post("/ui/type", body);
    }

    /** Selects the first item containing the text. */
    public Response select(String name, String text) {
        var body = named(name);
        body.put("value", text);
        return post("/ui/select", body);
    }

    /** Sends a key, such as {@code ENTER}, to a component. */
    public Response key(String name, String key) {
        var body = named(name);
        body.put("key", key);
        return post("/ui/key", body);
    }

    /** Answers the open file dialog. */
    public Response chooseFile(Path... paths) {
        return post("/ui/choose-file", Map.of("paths", Arrays.stream(paths).map(Path::toString).toList()));
    }

    /** Saves unsaved input, without leaving the form. */
    public Response save() {
        return post("/save", Map.of());
    }

    /**
     * Waits until a component contains the text. For a list, an item has to contain
     * it.
     */
    public void waitForText(String name, String text) {
        waitFor(Map.of("name", name), "showing", text);
    }

    /** Like {@link #waitForText(String, String)}, for work which can take longer than 5 seconds. */
    public void waitForResult(String name, String text) {
        post("/ui/wait", Map.of("selector", Map.of("name", name), "condition", "showing", "containsText", text,
                "timeoutMillis", 30_000));
    }

    /** Waits until no showing component with the name contains the text. */
    public void waitForNoText(String name, String text) {
        waitFor(Map.of("name", name), "gone", text);
    }

    public void waitForEnabled(String name) {
        waitFor(Map.of("name", name), "enabled", null);
    }

    public void waitForDialog(String text) {
        waitFor(Map.of("role", "JOptionPane"), "showing", null);
        assertEquals(true, dialogs().stream().anyMatch(d -> String.valueOf(d.get("message")).contains(text)),
                () -> "Dialogs: " + dialogs());
    }

    private void waitFor(Map<String, ?> selector, String condition, String containsText) {
        var body = new HashMap<String, Object>(Map.of("selector", selector, "condition", condition));
        if (containsText != null)
            body.put("containsText", containsText);
        post("/ui/wait", body);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> dialogs() {
        return (List<Map<String, Object>>) send("GET", "/state", null).body.get("dialogs");
    }

    /** The descriptions of all showing components with the name. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> query(String name) {
        return (List<Map<String, Object>>) send("GET", "/ui/query?showing=true&name=" + name, null).body
                .get("matches");
    }

    public List<String> texts(String name) {
        return query(name).stream().map(component -> (String) component.get("text")).toList();
    }

    @SuppressWarnings("unchecked")
    public List<String> items(String name) {
        assertEquals(1, query(name).size(), name);
        return (List<String>) query(name).get(0).get("items");
    }
}
