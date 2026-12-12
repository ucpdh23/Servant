package es.xan.servantv3.productivity;

import es.xan.servantv3.messages.HNData;
import es.xan.servantv3.messages.HNSearchRequest;
import es.xan.servantv3.weather.WeatherUtils;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.jsoup.Jsoup;
import org.jsoup.select.Elements;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class ProductivityUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProductivityUtils.class);

    public static List<HNData> resolveData() {
        LOGGER.info("Resolving data from hn");
        List<HNData> output = new ArrayList<>();
        try {
            org.jsoup.nodes.Document doc = Jsoup.connect("https://histre.com/hn/").get();

            Elements cards = doc.select(".card-body");

            for (org.jsoup.nodes.Element priceRow : cards) {
                Elements links = priceRow.select("a.fs-3");
                if (links.size() < 1) continue;
                org.jsoup.nodes.Element link = links.get(0);
                LOGGER.info("[{}]", link);
                String url = link.attr("href");
                String name = link.text();
                LOGGER.info("[{}-{}]", url, name);
                
                LOGGER.info("[{}]", priceRow);

                Elements contents = priceRow.select("div.text-muted");
                org.jsoup.nodes.Element content = contents.get(0);
                Elements hnLinks = content.select("a");
                org.jsoup.nodes.Element hnlink = hnLinks.get(0);
                String comments_text = hnlink.text();
                comments_text = RegExUtils.removeAll(comments_text, " comment(s)?");
                Integer comments = Integer.parseInt(comments_text);
                String commentsUrl = hnlink.attr("href");

                List<String> tags = new ArrayList<>();
                Elements tags_elements = priceRow.select("div.btn-group");
                for (org.jsoup.nodes.Element tag_element : tags_elements) {
                    String tag = tag_element.text();
                    if (StringUtils.isNotEmpty(tag))
                        tags.add(tag_element.text());
                }

                String date = computeDate(0);
                output.add(new HNData(url, name, comments, commentsUrl, StringUtils.join(tags), date, 0));
            }

        } catch (Exception e) {
            LOGGER.warn(e.getLocalizedMessage(), e);
        }

        return output;
    }

    public static  String computeDate(int minusDays) {
        // Get the current date
        LocalDate currentDate = LocalDate.now();
        LocalDate actualDate = currentDate.minusDays(minusDays);

        // Define the formatter for yyyyMMdd
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");

        // Format the current date as a string
        String formattedDate = actualDate.format(formatter);

        // Print the formatted date
        return formattedDate;
    }


    /**
     * Inserta o actualiza un item en la tabla productivity_hn.
     * Previene SQL injection usando PreparedStatement y valida entradas básicas.
     */
    public static void upsertItem(Connection conn, HNData item) {
        boolean previousAutoCommit = true;

        try {
            previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false); // hacemos la operación atómica

            // 1) Comprobar existencia usando PreparedStatement (previene SQL injection)
            String selectSql = "SELECT 1 FROM productivity_hn WHERE url = ? AND date = ?";
            try (PreparedStatement selectStmt = conn.prepareStatement(selectSql)) {
                selectStmt.setString(1, sanitizeAndLimit(item.getUrl(), 200)); // validación básica
                selectStmt.setString(2, item.getDate());      // setDateParam maneja distintos tipos

                boolean found = false;
                try (ResultSet rs = selectStmt.executeQuery()) {
                    found = rs.next();
                }

                if (found) {
                    // 2) Si existe -> UPDATE (solo los campos indicados)
                    String updateSql = "UPDATE productivity_hn SET name = ?, comments_url = ?, comments_counter = ?, tags = ?, times = times + 1 WHERE url = ? AND date = ?";
                    try (PreparedStatement updateStmt = conn.prepareStatement(updateSql)) {
                        // Asumimos comments -> String o int según tu modelo
                        setObjectOrNull(updateStmt, 1, item.getName());
                        setObjectOrNull(updateStmt, 2, item.getCommentsUrl());
                        setObjectOrNull(updateStmt, 3, item.getCommentsCounter());
                        setObjectOrNull(updateStmt, 4, sanitizeAndLimit(item.getTags(), 1000));
                        updateStmt.setString(5, sanitizeAndLimit(item.getUrl(), 500));
                        updateStmt.setString( 6, item.getDate());

                        int updated = updateStmt.executeUpdate();
                        if (updated == 0) {
                            // Esto no debería ocurrir porque ya comprobamos existencia, pero podemos registrarlo
                            System.err.println("Advertencia: UPDATE no afectó filas aunque el SELECT indicó existencia.");
                        }
                    }
                } else {
                    // 3) Si no existe -> INSERT
                    String insertSql = "INSERT INTO productivity_hn (url, name, date, comments_url, comments_counter, tags, times) VALUES (?, ?, ?, ?, ?, ?, ?)";
                    try (PreparedStatement insertStmt = conn.prepareStatement(insertSql)) {
                        insertStmt.setString(1, sanitizeAndLimit(item.getUrl(), 500));
                        insertStmt.setString(2, sanitizeAndLimit(item.getName(), 700));

                        insertStmt.setString( 3, item.getDate());

                        setObjectOrNull(insertStmt, 4, item.getCommentsUrl());
                        setObjectOrNull(insertStmt, 5, item.getCommentsCounter());
                        setObjectOrNull(insertStmt, 6, sanitizeAndLimit(item.getTags(), 1000));
                        setObjectOrNull(insertStmt, 7, 1);

                        insertStmt.executeUpdate();
                    }
                }
            }

            conn.commit();
        } catch (SQLException sqle) {
            try {
                conn.rollback();
            } catch (SQLException exRollback) {
                LOGGER.warn(exRollback.getMessage(), exRollback);
            }
            LOGGER.warn(sqle.getMessage(), sqle);
        } finally {
            try {
                conn.setAutoCommit(previousAutoCommit);
            } catch (SQLException e) {
                LOGGER.warn(e.getMessage(), e);
            }
        }
    }

    /**
     * Si el valor es null llama a setNull, sino setObject (para int/String/etc).
     */
    private static void setObjectOrNull(PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NULL);
        } else if (value instanceof Integer) {
            ps.setInt(index, (Integer) value);
        } else if (value instanceof Long) {
            ps.setLong(index, (Long) value);
        } else {
            ps.setObject(index, value);
        }
    }

    /**
     * Validación básica y limitación de longitud para evitar inputs demasiado grandes.
     * Ajusta límites según tu esquema.
     */
    private static String sanitizeAndLimit(String input, int maxLength) {
        if (input == null) return null;
        String trimmed = input.trim();
        if (trimmed.length() > maxLength) {
            return trimmed.substring(0, maxLength); // truncamos para evitar inserts enormes
        }
        return trimmed;
    }



    public static void main(String agrs[]) {
        System.out.println(resolveData());
    }

    public static List<HNData> resolveDateData(Connection conn, String date) {
        List<HNData> output = new ArrayList<>();
        try {
            String selectSql = "SELECT url, name, comments_url, comments_counter, tags, date, times FROM productivity_hn WHERE date = ? ORDER BY times DESC";
            try (PreparedStatement selectStmt = conn.prepareStatement(selectSql)) {
                selectStmt.setString(1, date);

                try (ResultSet rs = selectStmt.executeQuery()) {
                    while (rs.next()) {
                        String url = rs.getString(1);
                        String name = rs.getString(2);
                        String comments_url = rs.getString(3);
                        Integer comments_counter = rs.getInt(4);
                        String tags = rs.getString(5);
                        String _date = rs.getString(6);
                        Integer times = rs.getInt(7);

                        output.add(new HNData(url, name != null? name : "", comments_counter, comments_url, tags, _date, times));
                    }
                }
            }
        } catch (SQLException e) {
            LOGGER.error(e.getMessage(), e);
        }

        return output;
    }

    /**
     * Looks up a previously computed summary of a HN discussion's comments, cached by
     * ProductivityVerticle.Actions.SUMMARIZE_HN_COMMENTS so it isn't recomputed on every request.
     */
    public static Optional<String> getCachedSummary(Connection conn, String itemId) {
        String sql = "SELECT summary FROM hn_comment_summary WHERE item_id = ?";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, itemId);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.ofNullable(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return Optional.empty();
    }

    public static void saveSummary(Connection conn, String itemId, String summary) {
        String sql = "INSERT OR REPLACE INTO hn_comment_summary (item_id, summary, created_at) VALUES (?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, itemId);
            stmt.setString(2, summary);
            stmt.setString(3, Instant.now().toString());

            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }
    }

    /**
     * How interesting (0-10) a HN item is, see ProductivityVerticle.Actions.SET_IMPORTANCE.
     * Defaults to 0 when the item has never been marked.
     */
    public static int getInteresting(Connection conn, String itemId) {
        String sql = "SELECT interesting FROM hn_item_flag WHERE item_id = ?";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, itemId);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return 0;
    }

    public static void setInteresting(Connection conn, String itemId, int interesting) {
        int clamped = Math.max(0, Math.min(10, interesting));

        String sql = "INSERT OR REPLACE INTO hn_item_flag (item_id, interesting, updated_at) VALUES (?, ?, ?)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, itemId);
            stmt.setInt(2, clamped);
            stmt.setString(3, Instant.now().toString());

            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }
    }

    private static final java.util.Map<String, String> SORT_COLUMNS = java.util.Map.of(
            "date", "date",
            "comments", "comments_counter"
    );

    /**
     * Builds the WHERE clause (and its bound values, in order) shared by searchItems and
     * countItems, from a HNSearchRequest. Never interpolates request values directly into SQL.
     */
    /**
     * The `date` column is stored as yyyyMMdd (see computeDate), but callers (notably the LLM
     * behind the MCP tool) cannot be relied on to always send that exact format - it has been
     * observed sending ISO "yyyy-MM-dd" instead, which silently matched nothing. Strip anything
     * that isn't a digit so both forms (and "yyyy/MM/dd") resolve to the same yyyyMMdd value.
     */
    private static String normalizeDate(String date) {
        return date == null ? null : date.replaceAll("[^0-9]", "");
    }

    private static String buildSearchWhereClause(HNSearchRequest filter, List<Object> params) {
        StringBuilder where = new StringBuilder();

        String dateFrom = normalizeDate(filter.getDateFrom());
        String dateTo = normalizeDate(filter.getDateTo());

        if (StringUtils.isNotBlank(dateFrom) && StringUtils.isNotBlank(dateTo)) {
            where.append(" AND date BETWEEN ? AND ?");
            params.add(dateFrom);
            params.add(dateTo);
        } else if (StringUtils.isNotBlank(dateFrom)) {
            where.append(" AND date >= ?");
            params.add(dateFrom);
        } else if (StringUtils.isNotBlank(dateTo)) {
            where.append(" AND date <= ?");
            params.add(dateTo);
        }

        if (StringUtils.isNotBlank(filter.getTag())) {
            where.append(" AND tags LIKE ?");
            params.add("%" + filter.getTag() + "%");
        }

        if (StringUtils.isNotBlank(filter.getTitleContains())) {
            where.append(" AND name LIKE ?");
            params.add("%" + filter.getTitleContains() + "%");
        }

        return where.toString();
    }

    /**
     * Searches productivity_hn with optional date range / tag filters, sorted and paginated.
     * sortBy/sortDir are resolved against a fixed whitelist before being used in the SQL, so
     * request values are never interpolated directly into the query.
     *
     * A story that is still trending gets re-captured on every following day as a separate row
     * (productivity_hn is keyed by (url, date)), which otherwise makes the same story show up
     * several times - with different comment counts - in something like "top 10 by comments".
     * GROUP BY url collapses those into one row per story; the single MAX(comments_counter)
     * aggregate makes SQLite pick every other displayed column (name, tags, date, ...) from
     * that same highest-comment-count row (documented SQLite behaviour for bare columns next to
     * a single min()/max() aggregate).
     */
    public static List<HNData> searchItems(Connection conn, HNSearchRequest filter) {
        List<HNData> output = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        String where = buildSearchWhereClause(filter, params);

        String sortColumn = SORT_COLUMNS.getOrDefault(filter.getSortBy(), "date");
        String sortDir = "asc".equalsIgnoreCase(filter.getSortDir()) ? "ASC" : "DESC";

        int pageSize = filter.getPageSize() > 0 ? filter.getPageSize() : 20;
        int page = filter.getPage() > 0 ? filter.getPage() : 1;

        String sql = "SELECT url, name, comments_url, MAX(comments_counter) as comments_counter, tags, date, times FROM productivity_hn"
                + " WHERE 1=1" + where + " GROUP BY url ORDER BY " + sortColumn + " " + sortDir + " LIMIT ? OFFSET ?";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            int index = bindParams(stmt, params);
            stmt.setInt(index++, pageSize);
            stmt.setInt(index, (page - 1) * pageSize);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(2);
                    output.add(new HNData(rs.getString(1), name != null ? name : "", rs.getInt(4),
                            rs.getString(3), rs.getString(5), rs.getString(6), rs.getInt(7)));
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return output;
    }

    public static int countItems(Connection conn, HNSearchRequest filter) {
        List<Object> params = new ArrayList<>();
        String where = buildSearchWhereClause(filter, params);
        String sql = "SELECT COUNT(DISTINCT url) FROM productivity_hn WHERE 1=1" + where;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            bindParams(stmt, params);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return 0;
    }

    private static int bindParams(PreparedStatement stmt, List<Object> params) throws SQLException {
        int index = 1;
        for (Object param : params) {
            stmt.setString(index++, (String) param);
        }
        return index;
    }

    public static String getResult(Message<Object> msg) {
        String output = "";

        final JsonObject response = (JsonObject) msg.body();

        JsonArray result = response.getJsonArray("result");
        List list = result.getList();

        output += "" + list.size() + " items\n";

        int items = 0;
        for (Object item : list) {
            JsonObject news = (JsonObject) item;

            String name = news.getString("name");
            String url = news.getString("url");
            String comments_url = news.getString("commentsUrl");
            Integer comments_counter = news.getInteger("commentsCounter");
            String tags = news.getString("tags");

            output += "[" + name + "](" + url + ") [" + comments_counter + "](" + comments_url + ") "  + tags + "\n";

            items++;

            if (items > 15) break;
        }

        return output;
    }

    /**
     * Formats the reply of ProductivityVerticle.Actions.SEARCH_ITEMS for Telegram/NLP, same style
     * as getResult but reading the paginated {items, page, pageSize, total} shape and including
     * the hasSummary/interesting markers.
     */
    public static String getSearchResult(Message<Object> msg) {
        final JsonObject response = (JsonObject) msg.body();
        JsonObject result = response.getJsonObject("result");
        JsonArray items = result.getJsonArray("items");

        StringBuilder output = new StringBuilder();
        output.append(items.size()).append(" de ").append(result.getInteger("total")).append(" noticias")
                .append(" (página ").append(result.getInteger("page")).append(")\n");

        for (Object item : items.getList()) {
            JsonObject news = (JsonObject) item;

            String name = news.getString("name");
            String url = news.getString("url");
            String commentsUrl = news.getString("commentsUrl");
            Integer commentsCounter = news.getInteger("commentsCounter");
            String tags = news.getString("tags");
            String date = news.getString("date");
            boolean hasSummary = Boolean.TRUE.equals(news.getBoolean("hasSummary"));
            Integer interesting = news.getInteger("interesting");

            output.append("[").append(name).append("](").append(url).append(") [")
                    .append(commentsCounter).append("](").append(commentsUrl).append(") ")
                    .append(date).append(" ").append(tags);

            if (interesting != null && interesting > 0) {
                output.append(" ⭐").append(interesting);
            }
            if (hasSummary) {
                output.append(" ✅resumen");
            }
            output.append("\n");
        }

        return output.toString();
    }

    /**
     * Formats the reply of ProductivityVerticle.Actions.GET_SUMMARY_STATUS for Telegram/NLP.
     */
    public static String getSummaryStatusResult(Message<Object> msg) {
        final JsonObject response = (JsonObject) msg.body();
        JsonObject result = response.getJsonObject("result");

        boolean hasSummary = Boolean.TRUE.equals(result.getBoolean("hasSummary"));
        Integer interesting = result.getInteger("interesting");
        String interestingSuffix = (interesting != null && interesting > 0) ? "\n\n⭐" + interesting : "";

        if (!hasSummary) {
            return "Todavía no hay resumen generado para esa noticia" + interestingSuffix;
        }

        return result.getString("summary") + interestingSuffix;
    }
}
