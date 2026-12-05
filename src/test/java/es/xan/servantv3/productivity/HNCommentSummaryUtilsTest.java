package es.xan.servantv3.productivity;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HNCommentSummaryUtilsTest {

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
}
