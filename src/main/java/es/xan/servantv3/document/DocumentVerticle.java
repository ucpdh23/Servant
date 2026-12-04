package es.xan.servantv3.document;

import es.xan.servantv3.AbstractServantVerticle;
import es.xan.servantv3.Action;
import es.xan.servantv3.Constant;
import es.xan.servantv3.MessageBuilder;
import es.xan.servantv3.dropbox.DropboxVerticle;
import es.xan.servantv3.messages.GenerateDocumentRequest;
import es.xan.servantv3.messages.UploadFileRequest;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Generates documents (right now: markdown with optional ```mermaid diagrams -> PDF) and stores
 * them in Dropbox via the {@link DropboxVerticle}, so they show up on devices (e.g. a Supernote
 * with Dropbox configured as a storage source) that browse that Dropbox folder directly.
 *
 * Configuration (DocumentVerticle section):
 * <pre>
 * {
 *   "mmdcPath": "mmdc"
 * }
 * </pre>
 */
public class DocumentVerticle extends AbstractServantVerticle {

	private static final Logger LOGGER = LoggerFactory.getLogger(DocumentVerticle.class);

	private static final Pattern VALID_NAME = Pattern.compile("^[A-Za-z0-9_-]+$");

	private MarkdownToPdfRenderer mRenderer;

	public DocumentVerticle() {
		super(Constant.DOCUMENT_VERTICLE);

		supportedActions(Actions.values());
	}

	@Override
	public void start() {
		super.start();

		final JsonObject configuration = Vertx.currentContext().config().getJsonObject("DocumentVerticle");
		this.mRenderer = new MarkdownToPdfRenderer(configuration.getString("mmdcPath", "mmdc"));

		LOGGER.info("started DocumentVerticle");
	}

	public enum Actions implements Action {
		GENERATE_DOCUMENT(GenerateDocumentRequest.class)
		;

		private final Class<?> mMessageClass;

		Actions(Class<?> messageClass) {
			this.mMessageClass = messageClass;
		}

		@Override
		public Class<?> getPayloadClass() {
			return mMessageClass;
		}
	}

	public void generate_document(GenerateDocumentRequest request, Message<Object> msg) {
		if (!isValidName(request.getProject()) || !isValidName(request.getDocument())) {
			replyError(msg, "Los nombres de 'project' y 'document' solo pueden contener letras, "
				+ "números, '-' y '_'");
			return;
		}

		if (request.getMarkdown() == null || request.getMarkdown().isBlank()) {
			replyError(msg, "El cuerpo de la petición (markdown) no puede estar vacío");
			return;
		}

		LOGGER.debug("generating document [{}/{}]", request.getProject(), request.getDocument());

		try {
			// Runs on the worker thread the framework already dispatches actions on,
			// so this blocking render (markdown parsing + mermaid-cli subprocess + PDF layout) is safe here.
			final byte[] pdf = this.mRenderer.renderMarkdownToPdf(request.getDocument(), request.getMarkdown());

			final UploadFileRequest uploadRequest = new UploadFileRequest(
				request.getProject() + "/" + request.getDocument() + ".pdf",
				Base64.getEncoder().encodeToString(pdf));

			publishAction(DropboxVerticle.Actions.UPLOAD_FILE, uploadRequest, reply -> {
				if (reply.succeeded()) {
					msg.reply(reply.result().body());
				} else {
					replyError(msg, reply.cause().getMessage());
				}
			});
		} catch (Exception e) {
			LOGGER.error("failed to generate document [{}/{}]", request.getProject(), request.getDocument(), e);
			replyError(msg, e.getMessage());
		}
	}

	private static boolean isValidName(String value) {
		return value != null && VALID_NAME.matcher(value).matches();
	}

	private static void replyError(Message<Object> msg, String message) {
		MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();
		reply.setError();
		reply.setMessage(message);
		msg.reply(reply.build());
	}
}
