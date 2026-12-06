package es.xan.servantv3.productivity;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import es.xan.servantv3.*;
import es.xan.servantv3.messages.HNData;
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
        Connection connection = App.connection;

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();

        Optional<String> cached = ProductivityUtils.getCachedSummary(connection, itemId);
        if (cached.isPresent()) {
            builder.setOk();
            builder.setMessage(cached.get());
            message.reply(builder.build());
            return;
        }

        if (this.mSummaryChatModel == null) {
            builder.setError();
            builder.setMessage("El resumen de comentarios no está disponible: falta configuración del modelo LLM");
            message.reply(builder.build());
            return;
        }

        try {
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

            builder.setOk();
            builder.setMessage(summaryWithLinks);
        } catch (Exception e) {
            LOGGER.warn("Error summarizing HN comments for item [{}]", itemId, e);
            builder.setError();
            builder.setMessage("No se ha podido generar el resumen: " + e.getMessage());
        }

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
