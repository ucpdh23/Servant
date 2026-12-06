package es.xan.servantv3.productivity;

import dev.langchain4j.model.chat.ChatModel;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Downloads a Hacker News discussion's comments from the Algolia HN API and summarizes them
 * with a LLM, one top-level thread at a time (and, within a thread, one chunk at a time if the
 * thread is too long), to keep every call within a reasonable context size.
 */
public class HNCommentSummaryUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(HNCommentSummaryUtils.class);

    private static final String ALGOLIA_ITEM_URL = "https://hn.algolia.com/api/v1/items/";

    private static final int MAX_THREAD_CHARS = 12000;

    // Más allá de esta profundidad se deja de bajar por el hilo: acota el tamaño de los hilos muy
    // anidados y evita que una discusión degenere en un intercambio de réplicas de poco valor.
    private static final int MAX_DEPTH = 6;

    private static final int MAX_LINKS = 20;

    // Package-private (not private) so tests can assert against it directly instead of duplicating the literal.
    static final String SKIP_THREAD_TOKEN = "DESCARTAR_HILO";

    private static final Pattern ITEM_ID_PATTERN = Pattern.compile("id=(\\d+)");

    /**
     * Extracts the numeric HN item id from a comments URL (absolute or relative), or null if
     * none is found.
     */
    public static String extractItemId(String commentsUrl) {
        if (commentsUrl == null) {
            return null;
        }

        Matcher matcher = ITEM_ID_PATTERN.matcher(commentsUrl);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static final CloseableHttpClient HTTP_CLIENT = HttpClients.custom()
            .setDefaultRequestConfig(RequestConfig.custom()
                    .setConnectTimeout(10000)
                    .setSocketTimeout(30000)
                    .build())
            .build();

    // Los hilos de nivel superior son independientes entre sí: resumirlos en paralelo (en vez de
    // uno tras otro) evita que una discusión con muchos hilos tarde tanto que agote el timeout del
    // caller.
    private static final ExecutorService THREAD_SUMMARY_EXECUTOR = Executors.newFixedThreadPool(4);

    public static JsonObject fetchItemTree(String itemId) throws IOException {
        HttpGet request = new HttpGet(ALGOLIA_ITEM_URL + itemId);

        try (CloseableHttpResponse response = HTTP_CLIENT.execute(request)) {
            int status = response.getStatusLine().getStatusCode();
            String body = EntityUtils.toString(response.getEntity());

            if (status != 200) {
                throw new IOException("La API de Algolia HN respondió con el estado " + status);
            }

            return new JsonObject(body);
        }
    }

    /**
     * Flattens a thread (a top-level comment and every reply nested under it, up to MAX_DEPTH)
     * into plain text, one line per comment, indented by depth. Deleted/dead comments (no text)
     * are skipped, but their replies are still visited.
     */
    public static String flattenThread(JsonObject threadRoot) {
        StringBuilder out = new StringBuilder();
        flattenNode(threadRoot, 0, out);
        return out.toString();
    }

    private static void flattenNode(JsonObject node, int depth, StringBuilder out) {
        if (depth > MAX_DEPTH) {
            return;
        }

        String text = node.getString("text");

        if (StringUtils.isNotBlank(text)) {
            String author = node.getString("author", "anónimo");
            String plainText = Jsoup.parse(text).text();

            out.append(StringUtils.repeat("  ", depth))
                    .append(author).append(": ").append(plainText).append("\n");
        }

        JsonArray children = node.getJsonArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                JsonObject child = children.getJsonObject(i);
                if (child != null) {
                    flattenNode(child, depth + 1, out);
                }
            }
        }
    }

    /**
     * Extracts the (external, deduplicated) links mentioned anywhere in a discussion's comments,
     * up to MAX_DEPTH and MAX_LINKS, in first-seen order. Purely programmatic (no LLM involved):
     * just parses the HTML of each comment and reads its anchors.
     */
    public static List<String> extractLinks(JsonArray threads) {
        Set<String> links = new LinkedHashSet<>();

        for (int i = 0; i < threads.size() && links.size() < MAX_LINKS; i++) {
            JsonObject threadRoot = threads.getJsonObject(i);
            if (threadRoot != null) {
                collectLinks(threadRoot, 0, links);
            }
        }

        return new ArrayList<>(links);
    }

    private static void collectLinks(JsonObject node, int depth, Set<String> links) {
        if (depth > MAX_DEPTH || links.size() >= MAX_LINKS) {
            return;
        }

        String text = node.getString("text");
        if (StringUtils.isNotBlank(text)) {
            for (Element anchor : Jsoup.parse(text).select("a[href]")) {
                String href = anchor.attr("href");
                if (StringUtils.isNotBlank(href) && !href.contains("news.ycombinator.com")) {
                    links.add(href);
                }
            }
        }

        JsonArray children = node.getJsonArray("children");
        if (children != null) {
            for (int i = 0; i < children.size() && links.size() < MAX_LINKS; i++) {
                JsonObject child = children.getJsonObject(i);
                if (child != null) {
                    collectLinks(child, depth + 1, links);
                }
            }
        }
    }

    /**
     * Splits a flattened thread into chunks of at most maxChars, never breaking a comment
     * (a line) across two chunks.
     */
    public static List<String> chunkText(String text, int maxChars) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String line : text.split("\n")) {
            if (current.length() > 0 && current.length() + line.length() + 1 > maxChars) {
                chunks.add(current.toString());
                current = new StringBuilder();
            }
            current.append(line).append("\n");
        }

        if (current.length() > 0) {
            chunks.add(current.toString());
        }

        return chunks;
    }

    /**
     * Summarizes a single top-level thread. If it is small enough, one LLM call suffices;
     * otherwise it's chunked, each chunk summarized independently, and those partial summaries
     * combined into one summary for the whole thread.
     *
     * If the thread is short enough to be judged in one call and its root comment is just a joke
     * / pun / meme with no substantial content, the whole thread is discarded (returns null) — a
     * long thread (one that needs chunking) is assumed to have generated real discussion
     * regardless of its root comment's tone, so this check only applies to the direct case.
     */
    public static String summarizeThread(ChatModel model, String title, String threadText) {
        if (StringUtils.isBlank(threadText)) {
            return null;
        }

        if (threadText.length() <= MAX_THREAD_CHARS) {
            String response = callModel(model, "Este es un hilo de comentarios de la discusión de Hacker "
                    + "News \"" + title + "\". Si el comentario inicial de este hilo es solo una broma, un "
                    + "juego de palabras o un comentario sin contenido sustancial, y el resto del hilo "
                    + "tampoco aporta nada relevante a la discusión, responde EXACTAMENTE con la palabra '"
                    + SKIP_THREAD_TOKEN + "' y nada más. En caso contrario, resume las ideas principales y "
                    + "los puntos de vista expresados en este hilo en como máximo 4 bullet points, en "
                    + "español, cada uno de una frase corta (formato '- descripción breve'), sin "
                    + "introducción ni conclusión:\n\n" + threadText);

            return SKIP_THREAD_TOKEN.equalsIgnoreCase(response.trim()) ? null : response;
        }

        List<String> partialSummaries = new ArrayList<>();
        for (String chunk : chunkText(threadText, MAX_THREAD_CHARS)) {
            partialSummaries.add(callModel(model, "Este es un fragmento parcial (no el hilo completo) de "
                    + "un hilo de comentarios largo de la discusión de Hacker News \"" + title + "\". Resume "
                    + "las ideas principales de este fragmento en como máximo 4 bullet points, en español, "
                    + "cada uno de una frase corta (formato '- descripción breve'):\n\n" + chunk));
        }

        String combined = String.join("\n\n", partialSummaries);
        return callModel(model, "Estos son los resúmenes parciales (en bullet points) de los distintos "
                + "fragmentos de un mismo hilo de comentarios largo de la discusión de Hacker News \""
                + title + "\". Combínalos en como máximo 4 bullet points, en español, cada uno de una frase "
                + "corta (formato '- descripción breve'), eliminando ideas repetidas:\n\n" + combined);
    }

    /**
     * Summarizes every top-level thread of the discussion concurrently (each thread is
     * independent of the others), instead of one after another, to keep the total wall-clock
     * time down for discussions with many threads.
     */
    public static List<String> summarizeThreadsInParallel(ChatModel model, String title, JsonArray threads) {
        List<CompletableFuture<String>> futures = new ArrayList<>();

        for (int i = 0; i < threads.size(); i++) {
            JsonObject threadRoot = threads.getJsonObject(i);
            if (threadRoot == null) continue;

            futures.add(CompletableFuture.supplyAsync(() -> {
                String threadText = flattenThread(threadRoot);
                return StringUtils.isBlank(threadText) ? null : summarizeThread(model, title, threadText);
            }, THREAD_SUMMARY_EXECUTOR));
        }

        return futures.stream()
                .map(CompletableFuture::join)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /**
     * Final reduce step: combines the summaries of every top-level thread into one summary of
     * the whole discussion's main ideas.
     */
    public static String combineThreadSummaries(ChatModel model, String title, List<String> perThreadSummaries) {
        if (perThreadSummaries.isEmpty()) {
            return "Este hilo todavía no tiene comentarios.";
        }

        StringBuilder combined = new StringBuilder();
        for (int i = 0; i < perThreadSummaries.size(); i++) {
            combined.append("Hilo ").append(i + 1).append(":\n").append(perThreadSummaries.get(i)).append("\n\n");
        }

        return callModel(model, "Aquí tienes los resúmenes (en bullet points) de los distintos hilos de "
                + "comentarios de la discusión de Hacker News \"" + title + "\". Combínalos en un resumen "
                + "final corto de como máximo 8 bullet points, en español. Cada bullet debe tener el formato "
                + "'- descripción breve' (una sola frase, sin subpuntos). No repitas ideas entre hilos, no "
                + "añadas introducción ni conclusión, y no incluyas más texto que la propia lista:\n\n"
                + combined);
    }

    private static String callModel(ChatModel model, String prompt) {
        try {
            return model.chat(prompt);
        } catch (Exception e) {
            LOGGER.warn("Error llamando al LLM para resumir comentarios de HN", e);
            throw new RuntimeException("No se ha podido generar el resumen con el LLM", e);
        }
    }
}
