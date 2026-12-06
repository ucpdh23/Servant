package es.xan.servantv3.productivity;

import dev.langchain4j.model.chat.ChatModel;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class HNCommentSummaryUtilsTest {

    /** Builds a chain reply -> reply -> reply ... `depth` levels deep under a root comment. */
    private static JsonObject chainOfDepth(int depth) {
        JsonObject node = new JsonObject().put("author", "user0").put("text", "root").put("children", new JsonArray());

        JsonObject current = node;
        for (int i = 1; i <= depth; i++) {
            JsonObject child = new JsonObject().put("author", "user" + i).put("text", "reply" + i).put("children", new JsonArray());
            current.put("children", new JsonArray().add(child));
            current = child;
        }

        return node;
    }

    @Test
    public void flattenThread_includesEveryCommentIndentedByDepth() {
        JsonObject reply = new JsonObject()
                .put("author", "bob")
                .put("text", "<p>I disagree</p>")
                .put("children", new JsonArray());

        JsonObject threadRoot = new JsonObject()
                .put("author", "alice")
                .put("text", "<p>First comment</p>")
                .put("children", new JsonArray().add(reply));

        String flattened = HNCommentSummaryUtils.flattenThread(threadRoot);

        assertEquals("alice: First comment\n  bob: I disagree\n", flattened);
    }

    @Test
    public void flattenThread_skipsDeletedCommentsButKeepsTheirReplies() {
        JsonObject reply = new JsonObject()
                .put("author", "bob")
                .put("text", "still here")
                .put("children", new JsonArray());

        JsonObject deletedRoot = new JsonObject()
                .put("author", null)
                .put("text", null)
                .put("children", new JsonArray().add(reply));

        String flattened = HNCommentSummaryUtils.flattenThread(deletedRoot);

        assertEquals("  bob: still here\n", flattened);
    }

    @Test
    public void chunkText_neverSplitsALineAcrossTwoChunks() {
        String text = "line1\nline2\nline3\nline4\n";

        List<String> chunks = HNCommentSummaryUtils.chunkText(text, 12);

        assertEquals(List.of("line1\nline2\n", "line3\nline4\n"), chunks);
    }

    @Test
    public void chunkText_fitsEverythingInOneChunkWhenUnderTheLimit() {
        String text = "line1\nline2\n";

        List<String> chunks = HNCommentSummaryUtils.chunkText(text, 1000);

        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).contains("line1"));
        assertTrue(chunks.get(0).contains("line2"));
    }

    @Test
    public void flattenThread_stopsDescendingPastMaxDepth() {
        // 10 levels deep, well past MAX_DEPTH (6): replies beyond that depth must be dropped.
        JsonObject root = chainOfDepth(10);

        String flattened = HNCommentSummaryUtils.flattenThread(root);

        assertTrue(flattened.contains("user0: root"));
        assertTrue(flattened.contains("user6: reply6"));
        assertFalse(flattened.contains("user7: reply7"));
        assertFalse(flattened.contains("reply10"));
    }

    @Test
    public void extractLinks_collectsExternalLinksButSkipsSelfLinksAndDuplicates() {
        JsonObject reply = new JsonObject()
                .put("author", "bob")
                .put("text", "<p>see <a href=\"https://example.com/article\">this</a> and "
                        + "<a href=\"https://news.ycombinator.com/item?id=1\">this other thread</a></p>")
                .put("children", new JsonArray());

        JsonObject threadRoot = new JsonObject()
                .put("author", "alice")
                .put("text", "<p>check <a href=\"https://example.com/article\">this out</a></p>")
                .put("children", new JsonArray().add(reply));

        List<String> links = HNCommentSummaryUtils.extractLinks(new JsonArray().add(threadRoot));

        assertEquals(List.of("https://example.com/article"), links);
    }

    @Test
    public void summarizeThread_discardsAJokeOnlyThread() {
        // ChatModel has no abstract method (every method is `default`, chaining down to one that
        // throws unless overridden), so a fake has to be an anonymous class overriding chat(String)
        // directly rather than a lambda.
        ChatModel jokeDetector = new ChatModel() {
            @Override
            public String chat(String userMessage) {
                return HNCommentSummaryUtils.SKIP_THREAD_TOKEN;
            }
        };

        String result = HNCommentSummaryUtils.summarizeThread(jokeDetector, "titulo", "alice: just a pun\n");

        assertNull(result);
    }

    @Test
    public void summarizeThread_returnsNullForBlankThread() {
        ChatModel neverCalled = new ChatModel() {
            @Override
            public String chat(String userMessage) {
                throw new AssertionError("the model must not be called for a blank thread");
            }
        };

        assertNull(HNCommentSummaryUtils.summarizeThread(neverCalled, "titulo", "   "));
    }
}
