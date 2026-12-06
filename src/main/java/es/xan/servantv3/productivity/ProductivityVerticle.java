package es.xan.servantv3.productivity;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import es.xan.servantv3.*;
import es.xan.servantv3.messages.HNData;
import es.xan.servantv3.messages.HNImportanceRequest;
import es.xan.servantv3.messages.HNSearchRequest;
import es.xan.servantv3.messages.HNSummaryReady;
import es.xan.servantv3.messages.HNSummaryRequest;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;


public class ProductivityVerticle extends AbstractServantVerticle {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProductivityVerticle.class);
    private UUID mScheduledTask;
    private ChatModel mSummaryChatModel;

    public ProductivityVerticle() throws SQLException  {
        super(Constant.PRODUCTIVITY_VERTICLE);

        initialize();

        supportedActions(ProductivityVerticle.Actions.values());
    }

    private void initialize() throws SQLException {
        LOGGER.info("loading known files...");

        try (Statement statement = App.connection.createStatement()) {
            statement.executeUpdate("create table if not exists productivity_hn (url string, name string, comments_counter INTEGER, comments_url string, tags string, date string, times INTEGER)");
            statement.executeUpdate("create table if not exists hn_comment_summary (item_id string primary key, summary string, created_at string)");
            statement.executeUpdate("create table if not exists hn_item_flag (item_id string primary key, interesting INTEGER default 0, updated_at string)");
        }
    }

    public void start() {
        super.start();

        vertx.setPeriodic(TimeUnit.MINUTES.toMillis(15), id -> { publishAction(Actions.RETRIEVE_HN_INFO); });

        // Reuses the same OpenAI-compatible model/credentials already configured for BrainVerticle's chatbot
        JsonObject brainConfig = Vertx.currentContext().config().getJsonObject("BrainVerticle");
        if (brainConfig != null) {
            this.mSummaryChatModel = OpenAiChatModel.builder()
                    .modelName(brainConfig.getString("model"))
                    .temperature(0D)
                    .apiKey(brainConfig.getString("secret"))
                    .build();
        } else {
            LOGGER.warn("No BrainVerticle configuration found, HN comment summarization will not be available");
        }

        LOGGER.info("Started ProductivityVerticle");
    }

    public enum Actions implements Action {
        RETRIEVE_HN_INFO(null),
        RESOLVE_YESTERDAY_ITEMS(null),
        RESOLVE_TODAY_ITEMS(null),
        SUMMARIZE_HN_COMMENTS(HNSummaryRequest.class),
        SEARCH_ITEMS(HNSearchRequest.class),
        GET_SUMMARY_STATUS(HNSummaryRequest.class),
        REQUEST_SUMMARY_ASYNC(HNSummaryRequest.class),
        SET_IMPORTANCE(HNImportanceRequest.class),
        ;

        private Class<?> mBeanClass;

        private Actions (Class<?> beanClass) {
            this.mBeanClass = beanClass;
        }

        @Override
        public Class<?> getPayloadClass() {
            return this.mBeanClass;
        }
    }

    public void retrieve_hn_info(Message<Object> message) {
        List<HNData> data = ProductivityUtils.resolveData();
        Connection connection = App.connection;

        for (HNData item : data) {
            ProductivityUtils.upsertItem(connection, item);
        }

    }

    public void resolve_today_items(Message<Object> message) {
        Connection connection = App.connection;

        // compute yesterday date
        String date = ProductivityUtils.computeDate(0);

        List<HNData> data = ProductivityUtils.resolveDateData(connection, date);
        List<JsonObject> items = data.stream().map(item -> { return JsonUtils.toJson(item);}).collect(Collectors.toList());

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        builder.setResult(items);

        message.reply(builder.build());
    }

    public void summarize_hn_comments(HNSummaryRequest request, Message<Object> message) {
        String itemId = request.getItemId();

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();

        if (this.mSummaryChatModel == null) {
            builder.setError();
            builder.setMessage("El resumen de comentarios no está disponible: falta configuración del modelo LLM");
            message.reply(builder.build());
            return;
        }

        try {
            builder.setOk();
            builder.setMessage(getOrGenerateSummary(itemId));
        } catch (Exception e) {
            LOGGER.warn("Error summarizing HN comments for item [{}]", itemId, e);
            builder.setError();
            builder.setMessage("No se ha podido generar el resumen: " + e.getMessage());
        }

        message.reply(builder.build());
    }

    /**
     * Returns the cached summary for a HN item, or downloads its comments and generates (and
     * caches) one if there isn't one yet. Shared by the synchronous SUMMARIZE_HN_COMMENTS (used
     * by the /hackernews/summary web page) and the fire-and-forget REQUEST_SUMMARY_ASYNC.
     */
    private String getOrGenerateSummary(String itemId) throws Exception {
        Connection connection = App.connection;

        Optional<String> cached = ProductivityUtils.getCachedSummary(connection, itemId);
        if (cached.isPresent()) {
            return cached.get();
        }

        JsonObject item = HNCommentSummaryUtils.fetchItemTree(itemId);
        String title = item.getString("title", "esta discusión de Hacker News");

        var children = item.getJsonArray("children");
        List<String> perThreadSummaries = children != null
                ? HNCommentSummaryUtils.summarizeThreadsInParallel(this.mSummaryChatModel, title, children)
                : new ArrayList<>();

        String summary = HNCommentSummaryUtils.combineThreadSummaries(this.mSummaryChatModel, title, perThreadSummaries);
        List<String> links = children != null ? HNCommentSummaryUtils.extractLinks(children) : new ArrayList<>();

        String summaryWithLinks = links.isEmpty()
                ? summary
                : summary + "\n\nEnlaces mencionados en los comentarios:\n"
                    + links.stream().map(link -> "- " + link).collect(Collectors.joining("\n"));

        ProductivityUtils.saveSummary(connection, itemId, summaryWithLinks);

        return summaryWithLinks;
    }

    public void search_items(HNSearchRequest request, Message<Object> message) {
        Connection connection = App.connection;

        List<HNData> rows = ProductivityUtils.searchItems(connection, request);
        int total = ProductivityUtils.countItems(connection, request);

        List<JsonObject> items = rows.stream().map(row -> {
            JsonObject json = JsonUtils.toJson(row);
            String itemId = HNCommentSummaryUtils.extractItemId(row.getCommentsUrl());

            boolean hasSummary = itemId != null && ProductivityUtils.getCachedSummary(connection, itemId).isPresent();
            int interesting = itemId != null ? ProductivityUtils.getInteresting(connection, itemId) : 0;

            json.put("itemId", itemId);
            json.put("hasSummary", hasSummary);
            json.put("interesting", interesting);
            return json;
        }).collect(Collectors.toList());

        JsonObject result = new JsonObject()
                .put("items", new io.vertx.core.json.JsonArray(items))
                .put("page", request.getPage())
                .put("pageSize", request.getPageSize())
                .put("total", total);

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        builder.setResult(result);

        message.reply(builder.build());
    }

    public void get_summary_status(HNSummaryRequest request, Message<Object> message) {
        Connection connection = App.connection;
        String itemId = request.getItemId();

        Optional<String> cached = ProductivityUtils.getCachedSummary(connection, itemId);
        int interesting = ProductivityUtils.getInteresting(connection, itemId);

        JsonObject result = new JsonObject()
                .put("hasSummary", cached.isPresent())
                .put("summary", cached.orElse(null))
                .put("interesting", interesting);

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        builder.setResult(result);

        message.reply(builder.build());
    }

    public void request_summary_async(HNSummaryRequest request, Message<Object> message) {
        String itemId = request.getItemId();

        MessageBuilder.ReplyBuilder ack = MessageBuilder.createReply();
        if (this.mSummaryChatModel == null) {
            ack.setError();
            ack.setMessage("El resumen de comentarios no está disponible: falta configuración del modelo LLM");
            message.reply(ack.build());
            return;
        }

        ack.setOk();
        ack.setMessage("Generación de resumen encolada");
        message.reply(ack.build());

        // El caller ya tiene su ack; a partir de aquí seguimos trabajando en este mismo hilo
        // bloqueante y el resultado se entrega vía Event, no como respuesta a este mensaje.
        try {
            JsonObject item = HNCommentSummaryUtils.fetchItemTree(itemId);
            String title = item.getString("title", "esta discusión de Hacker News");

            String summary = getOrGenerateSummary(itemId);

            publishEvent(Events.HN_SUMMARY_READY, new HNSummaryReady(title, summary));
        } catch (Exception e) {
            LOGGER.warn("Error generando de forma asíncrona el resumen para el item [{}]", itemId, e);
        }
    }

    public void set_importance(HNImportanceRequest request, Message<Object> message) {
        ProductivityUtils.setInteresting(App.connection, request.getItemId(), request.getInteresting());

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        message.reply(builder.build());
    }

    public void resolve_yesterday_items(Message<Object> message) {
        Connection connection = App.connection;

        // compute yesterday date
        String date = ProductivityUtils.computeDate(1);

        List<HNData> data = ProductivityUtils.resolveDateData(connection, date);

        LOGGER.info("data [{}]", data);
        
        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        List<JsonObject> items = data.stream().map(item -> { return JsonUtils.toJson(item);}).collect(Collectors.toList());

        LOGGER.info("items [{}]", items);
        
        builder.setOk();
        builder.setResult(items);

        message.reply(builder.build());
    }
}
