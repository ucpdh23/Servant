package es.xan.servantv3.productivity;

import es.xan.servantv3.messages.HNData;
import es.xan.servantv3.messages.HNSearchRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class ProductivityUtilsSearchTest {

    private Connection connection;

    @Before
    public void setUp() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("create table productivity_hn (url string, name string, comments_counter INTEGER, comments_url string, tags string, date string, times INTEGER)");
            statement.executeUpdate("create table hn_comment_summary (item_id string primary key, summary string, created_at string)");
            statement.executeUpdate("create table hn_item_flag (item_id string primary key, interesting INTEGER default 0, updated_at string)");
        }

        insert("https://a", "AI breakthrough", 50, "https://news.ycombinator.com/item?id=1", "[ai, research]", "20260101");
        insert("https://b", "Old kernel bug", 5, "https://news.ycombinator.com/item?id=2", "[linux, kernel]", "20260101");
        insert("https://c", "Web framework released", 200, "https://news.ycombinator.com/item?id=3", "[web, programming]", "20260102");
        insert("https://d", "Another AI piece", 10, "https://news.ycombinator.com/item?id=4", "[ai]", "20260103");
    }

    private void insert(String url, String name, int comments, String commentsUrl, String tags, String date) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(String.format(
                    "insert into productivity_hn values ('%s', '%s', %d, '%s', '%s', '%s', 1)",
                    url, name, comments, commentsUrl, tags, date));
        }
    }

    @After
    public void tearDown() throws SQLException {
        connection.close();
    }

    @Test
    public void searchItems_filtersByDateRange() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setDateFrom("20260102");
        filter.setDateTo("20260103");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(2, result.size());
    }

    @Test
    public void searchItems_acceptsIsoDateFormatTooNotJustYyyyMMdd() {
        // The chatbot behind the LLM has been observed sending "2026-11-06" for a yyyyMMdd
        // column, which used to silently match nothing.
        HNSearchRequest filter = new HNSearchRequest();
        filter.setDateFrom("2026-01-02");
        filter.setDateTo("2026-01-03");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(2, result.size());
    }

    @Test
    public void searchItems_collapsesTheSameUrlCapturedOnSeveralDaysIntoOneRow() throws SQLException {
        // A still-trending story gets re-captured every day it stays on the front page, each
        // time as its own row; a "top N by comments" must not show it more than once.
        insert("https://a", "AI breakthrough", 9000, "https://news.ycombinator.com/item?id=1", "[ai, research]", "20260102");

        HNSearchRequest filter = new HNSearchRequest();
        filter.setSortBy("comments");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        long matchingUrlA = result.stream().filter(item -> "https://a".equals(item.getUrl())).count();
        assertEquals(1, matchingUrlA);
        assertEquals(9000, result.get(0).getCommentsCounter());

        HNSearchRequest countFilter = new HNSearchRequest();
        assertEquals(4, ProductivityUtils.countItems(connection, countFilter));
    }

    @Test
    public void searchItems_filtersByTag() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setTag("ai");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(2, result.size());
    }

    @Test
    public void searchItems_filtersByTitleSubstringCaseInsensitively() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setTitleContains("ai br");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(1, result.size());
        assertEquals("AI breakthrough", result.get(0).getName());
    }

    @Test
    public void searchItems_combinesTitleSubstringWithDateRange() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setTitleContains("ai");
        filter.setDateFrom("20260103");
        filter.setDateTo("20260103");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(1, result.size());
        assertEquals("Another AI piece", result.get(0).getName());
    }

    @Test
    public void searchItems_titleSubstringMatchingNothingReturnsEmpty() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setTitleContains("astra");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals(0, result.size());
    }

    @Test
    public void searchItems_sortsByCommentsDescendingByDefault() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setSortBy("comments");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals("Web framework released", result.get(0).getName());
        assertEquals("AI breakthrough", result.get(1).getName());
    }

    @Test
    public void searchItems_sortsAscendingWhenRequested() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setSortBy("comments");
        filter.setSortDir("asc");

        List<HNData> result = ProductivityUtils.searchItems(connection, filter);

        assertEquals("Old kernel bug", result.get(0).getName());
    }

    @Test
    public void searchItems_paginates() {
        HNSearchRequest firstPage = new HNSearchRequest();
        firstPage.setSortBy("date");
        firstPage.setSortDir("asc");
        firstPage.setPage(1);
        firstPage.setPageSize(2);

        HNSearchRequest secondPage = new HNSearchRequest();
        secondPage.setSortBy("date");
        secondPage.setSortDir("asc");
        secondPage.setPage(2);
        secondPage.setPageSize(2);

        List<HNData> page1 = ProductivityUtils.searchItems(connection, firstPage);
        List<HNData> page2 = ProductivityUtils.searchItems(connection, secondPage);

        assertEquals(2, page1.size());
        assertEquals(2, page2.size());
        assertEquals("AI breakthrough", page1.get(0).getName());
        assertEquals("Web framework released", page2.get(0).getName());
    }

    @Test
    public void countItems_matchesTheSameFiltersAsSearchItems() {
        HNSearchRequest filter = new HNSearchRequest();
        filter.setTag("ai");

        assertEquals(2, ProductivityUtils.countItems(connection, filter));
    }

    @Test
    public void getInteresting_defaultsToZeroThenPersistsAfterSet() {
        assertEquals(0, ProductivityUtils.getInteresting(connection, "1"));

        ProductivityUtils.setInteresting(connection, "1", 8);

        assertEquals(8, ProductivityUtils.getInteresting(connection, "1"));
    }

    @Test
    public void setInteresting_clampsOutOfRangeValues() {
        ProductivityUtils.setInteresting(connection, "1", 99);
        assertEquals(10, ProductivityUtils.getInteresting(connection, "1"));

        ProductivityUtils.setInteresting(connection, "1", -5);
        assertEquals(0, ProductivityUtils.getInteresting(connection, "1"));
    }
}
