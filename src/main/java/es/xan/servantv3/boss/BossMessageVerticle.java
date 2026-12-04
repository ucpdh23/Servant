package es.xan.servantv3.boss;

import es.xan.servantv3.AbstractServantVerticle;
import es.xan.servantv3.Action;
import es.xan.servantv3.App;
import es.xan.servantv3.Constant;
import es.xan.servantv3.MessageBuilder;
import es.xan.servantv3.messages.DocumentMessage;
import es.xan.servantv3.messages.GetBossMessageRequest;
import es.xan.servantv3.messages.SendBossMessageRequest;
import es.xan.servantv3.messages.TextMessage;
import es.xan.servantv3.parrot.ParrotVerticle;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends messages to the boss that can be answered back from Telegram, keeping track of the
 * conversation in a local 'boss_messages' table (sqlite).
 *
 * Flow:
 * <ol>
 *     <li>{@link #send_message} stores the message and sends it to the boss (optionally with an
 *     attached file), tagging the Telegram text with "[Servant#id]" so the answer can later be
 *     correlated back to this row.</li>
 *     <li>When the boss replies (text or voice) to that Telegram message, the
 *     {@code BOSS_MESSAGE_ANSWER} NLP rule matches the "source: [Servant#id] ...(tab)received: ..."
 *     text produced by {@link es.xan.servantv3.parrot.TelegramService} and routes it to
 *     {@link #record_answer}, which stores the answer.</li>
 *     <li>{@link #get_message} returns the current state of a message (answered or not, answer,
 *     who answered, when).</li>
 * </ol>
 */
public class BossMessageVerticle extends AbstractServantVerticle {

	private static final Logger LOGGER = LoggerFactory.getLogger(BossMessageVerticle.class);

	private static final Pattern ANSWER_ID_PATTERN = Pattern.compile("\\[servant#(\\d+)\\]", Pattern.CASE_INSENSITIVE);

	private String mBoss;

	public BossMessageVerticle() {
		super(Constant.BOSSMESSAGE_VERTICLE);

		supportedActions(Actions.values());
	}

	@Override
	public void start() {
		super.start();

		try (Statement statement = App.connection.createStatement()) {
			statement.executeUpdate("create table if not exists boss_messages (" +
					"id INTEGER PRIMARY KEY AUTOINCREMENT, " +
					"text TEXT NOT NULL, " +
					"attachment_path TEXT, " +
					"sent_at INTEGER NOT NULL, " +
					"answered INTEGER NOT NULL DEFAULT 0, " +
					"answer TEXT, " +
					"answered_at INTEGER, " +
					"answered_by TEXT)");
		} catch (SQLException e) {
			LOGGER.error("cannot create table boss_messages", e);
		}

		final JsonArray masters = Vertx.currentContext().config().getJsonArray("masters");
		this.mBoss = masters.getJsonObject(0).getString("email");

		LOGGER.info("Started BossMessageVerticle");
	}

	public enum Actions implements Action {
		SEND_MESSAGE(SendBossMessageRequest.class),
		GET_MESSAGE(GetBossMessageRequest.class),
		RECORD_ANSWER(TextMessage.class)
		;

		private final Class<?> mBeanClass;

		Actions(Class<?> beanClass) {
			this.mBeanClass = beanClass;
		}

		@Override
		public Class<?> getPayloadClass() {
			return mBeanClass;
		}
	}

	public void send_message(SendBossMessageRequest request, Message<Object> msg) {
		final long id = insertMessage(request.getText(), request.getAttachmentPath());
		final String taggedText = "[Servant#" + id + "] " + request.getText();

		if (request.getAttachmentPath() != null && !request.getAttachmentPath().isBlank()) {
			publishAction(ParrotVerticle.Actions.SEND_DOCUMENT, new DocumentMessage(this.mBoss, taggedText, request.getAttachmentPath()));
		} else {
			publishAction(ParrotVerticle.Actions.SEND, new TextMessage(this.mBoss, taggedText));
		}

		MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();
		reply.setOk();
		reply.setId(String.valueOf(id));
		reply.setMessage("Consulta GET /message/" + id + " para conocer la respuesta del usuario.");
		msg.reply(reply.build());
	}

	public void get_message(GetBossMessageRequest request, Message<Object> msg) {
		final JsonObject row = selectMessage(request.getId());

		MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();
		if (row == null) {
			reply.setError();
			reply.setMessage("No existe ningún mensaje con id " + request.getId());
		} else {
			reply.setOk();
			reply.setResult(row);
		}

		msg.reply(reply.build());
	}

	public void record_answer(TextMessage raw, Message<Object> msg) {
		final String content = raw.getMessage();
		final String[] parts = content.split("\t", 2);
		final String sourcePart = parts[0];
		final String receivedPart = parts.length > 1 ? parts[1] : "";

		final Matcher matcher = ANSWER_ID_PATTERN.matcher(sourcePart);

		MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();

		if (!matcher.find()) {
			LOGGER.warn("received a boss answer that doesn't match any known message: [{}]", content);
			reply.setOk();
			reply.setMessage("");
			msg.reply(reply.build());
			return;
		}

		final long id = Long.parseLong(matcher.group(1));
		final String answer = receivedPart.startsWith("received: ") ? receivedPart.substring("received: ".length()) : receivedPart;

		updateAnswer(id, answer, raw.getUser());

		reply.setOk();
		reply.setMessage("Respuesta registrada, gracias.");
		msg.reply(reply.build());
	}

	private long insertMessage(String text, String attachmentPath) {
		final String sql = "INSERT INTO boss_messages (text, attachment_path, sent_at) VALUES (?, ?, ?)";

		try (PreparedStatement statement = App.connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
			statement.setString(1, text);
			statement.setString(2, attachmentPath);
			statement.setLong(3, System.currentTimeMillis());
			statement.executeUpdate();

			try (ResultSet keys = statement.getGeneratedKeys()) {
				keys.next();
				return keys.getLong(1);
			}
		} catch (SQLException e) {
			throw new RuntimeException("cannot insert boss_messages row", e);
		}
	}

	private void updateAnswer(long id, String answer, String answeredBy) {
		final String sql = "UPDATE boss_messages SET answered = 1, answer = ?, answered_at = ?, answered_by = ? WHERE id = ?";

		try (PreparedStatement statement = App.connection.prepareStatement(sql)) {
			statement.setString(1, answer);
			statement.setLong(2, System.currentTimeMillis());
			statement.setString(3, answeredBy);
			statement.setLong(4, id);
			statement.executeUpdate();
		} catch (SQLException e) {
			LOGGER.error("cannot update boss_messages row [{}]", id, e);
		}
	}

	private JsonObject selectMessage(long id) {
		final String sql = "SELECT id, text, attachment_path, sent_at, answered, answer, answered_at, answered_by " +
				"FROM boss_messages WHERE id = ?";

		try (PreparedStatement statement = App.connection.prepareStatement(sql)) {
			statement.setLong(1, id);

			try (ResultSet rs = statement.executeQuery()) {
				if (!rs.next()) return null;

				final long answeredAtRaw = rs.getLong("answered_at");
				final Long answeredAt = rs.wasNull() ? null : answeredAtRaw;

				return new JsonObject()
						.put("id", rs.getLong("id"))
						.put("text", rs.getString("text"))
						.put("attachmentPath", rs.getString("attachment_path"))
						.put("sentAt", rs.getLong("sent_at"))
						.put("answered", rs.getInt("answered") == 1)
						.put("answer", rs.getString("answer"))
						.put("answeredAt", answeredAt)
						.put("answeredBy", rs.getString("answered_by"));
			}
		} catch (SQLException e) {
			throw new RuntimeException("cannot query boss_messages row [" + id + "]", e);
		}
	}
}
