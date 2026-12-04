package es.xan.servantv3.document;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.openhtmltopdf.svgsupport.BatikSVGDrawer;
import com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Entities;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders a markdown document (optionally containing ```mermaid fenced code blocks) into a PDF,
 * suitable for reading on an e-ink device: large, high contrast type and vector (SVG) diagrams.
 * <p>
 * Mermaid blocks are rendered to SVG with the mermaid-cli tool (`mmdc`, from the
 * `@mermaid-js/mermaid-cli` npm package), which must be installed and reachable on the PATH
 * (or pointed at via {@code mmdcPath}).
 */
public class MarkdownToPdfRenderer {

	private static final Pattern MERMAID_BLOCK = Pattern.compile("```mermaid\\s*\\r?\\n([\\s\\S]*?)```", Pattern.MULTILINE);
	private static final long MERMAID_TIMEOUT_SECONDS = 60;

	private static final String CSS = """
		@page { size: A4; margin: 2cm; }
		body { font-family: 'Georgia', 'Times New Roman', serif; font-size: 14pt; line-height: 1.45; color: #000000; }
		h1, h2, h3, h4 { font-family: 'Helvetica', 'Arial', sans-serif; page-break-after: avoid; }
		h1 { font-size: 22pt; }
		h2 { font-size: 18pt; }
		h3 { font-size: 15pt; }
		pre, code { font-family: 'Courier New', monospace; font-size: 11pt; }
		pre { background: #f0f0f0; padding: 8px; white-space: pre-wrap; }
		table { border-collapse: collapse; width: 100%; }
		th, td { border: 1px solid #000000; padding: 4px 8px; }
		.mermaid-diagram { text-align: center; margin: 1.2em 0; }
		.mermaid-diagram svg { max-width: 100%; height: auto; }
		""";

	private final String mMmdcPath;

	public MarkdownToPdfRenderer(String mmdcPath) {
		this.mMmdcPath = (mmdcPath == null || mmdcPath.isBlank()) ? "mmdc" : mmdcPath;
	}

	public byte[] renderMarkdownToPdf(String title, String markdown) throws IOException, InterruptedException {
		final List<String> mermaidSources = new ArrayList<>();
		final String markdownWithPlaceholders = extractMermaidBlocks(markdown, mermaidSources);

		final List<String> mermaidSvgs = new ArrayList<>();
		for (String source : mermaidSources) {
			mermaidSvgs.add(renderMermaidToSvg(source));
		}

		String bodyHtml = renderMarkdownToHtml(markdownWithPlaceholders);
		for (int i = 0; i < mermaidSvgs.size(); i++) {
			bodyHtml = bodyHtml.replace(
				"<!--MERMAID_" + i + "-->",
				"<div class=\"mermaid-diagram\">" + mermaidSvgs.get(i) + "</div>");
		}

		final String fullHtml = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head>"
			+ "<meta charset=\"UTF-8\"/><title>" + escapeHtml(title) + "</title>"
			+ "<style>" + CSS + "</style>"
			+ "</head><body>" + bodyHtml + "</body></html>";

		return renderHtmlToPdf(toStrictXhtml(fullHtml));
	}

	private static String extractMermaidBlocks(String markdown, List<String> mermaidSourcesOut) {
		final Matcher matcher = MERMAID_BLOCK.matcher(markdown);
		final StringBuilder result = new StringBuilder();

		int lastEnd = 0;
		int index = 0;
		while (matcher.find()) {
			result.append(markdown, lastEnd, matcher.start());
			mermaidSourcesOut.add(matcher.group(1));
			result.append("\n<!--MERMAID_").append(index).append("-->\n");
			index++;
			lastEnd = matcher.end();
		}
		result.append(markdown.substring(lastEnd));

		return result.toString();
	}

	private String renderMermaidToSvg(String mermaidSource) throws IOException, InterruptedException {
		final Path tempDir = Files.createTempDirectory("servant-mermaid");
		try {
			final Path input = tempDir.resolve("diagram.mmd");
			final Path output = tempDir.resolve("diagram.svg");
			Files.writeString(input, mermaidSource, StandardCharsets.UTF_8);

			final ProcessBuilder processBuilder = new ProcessBuilder(
				mMmdcPath, "-i", input.toString(), "-o", output.toString(), "-b", "white");
			processBuilder.redirectErrorStream(true);

			final Process process;
			try {
				process = processBuilder.start();
			} catch (IOException e) {
				throw new IOException("No se ha podido ejecutar '" + mMmdcPath + "'. "
					+ "Instala mermaid-cli (npm install -g @mermaid-js/mermaid-cli) y asegúrate de que esté en el PATH.", e);
			}

			final String processOutput = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			final boolean finished = process.waitFor(MERMAID_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				throw new IOException("Timeout renderizando un diagrama mermaid (más de " + MERMAID_TIMEOUT_SECONDS + "s)");
			}
			if (process.exitValue() != 0) {
				throw new IOException("mermaid-cli devolvió un error: " + processOutput);
			}

			return stripXmlProlog(Files.readString(output, StandardCharsets.UTF_8));
		} finally {
			deleteRecursively(tempDir);
		}
	}

	private static String renderMarkdownToHtml(String markdown) {
		final MutableDataSet options = new MutableDataSet();
		options.set(Parser.EXTENSIONS, Arrays.asList(TablesExtension.create(), StrikethroughExtension.create()));

		final Parser parser = Parser.builder(options).build();
		final HtmlRenderer renderer = HtmlRenderer.builder(options).build();

		final Node document = parser.parse(markdown);
		return renderer.render(document);
	}

	private static byte[] renderHtmlToPdf(String xhtml) throws IOException {
		final PdfRendererBuilder builder = new PdfRendererBuilder();
		builder.useFastMode();
		builder.useSVGDrawer(new BatikSVGDrawer());
		builder.withHtmlContent(xhtml, null);

		final ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
		builder.toStream(outputStream);
		builder.run();

		return outputStream.toByteArray();
	}

	private static String toStrictXhtml(String html) {
		final Document document = Jsoup.parse(html, "", org.jsoup.parser.Parser.htmlParser());
		document.outputSettings()
			.syntax(Document.OutputSettings.Syntax.xml)
			.escapeMode(Entities.EscapeMode.xhtml)
			.charset(StandardCharsets.UTF_8);

		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + document.html();
	}

	private static String stripXmlProlog(String svg) {
		String trimmed = svg.trim();
		trimmed = trimmed.replaceFirst("^<\\?xml[^>]*\\?>\\s*", "");
		trimmed = trimmed.replaceFirst("^<!DOCTYPE[^>]*>\\s*", "");
		return trimmed;
	}

	private static String escapeHtml(String value) {
		return value == null ? "" : value
			.replace("&", "&amp;")
			.replace("<", "&lt;")
			.replace(">", "&gt;")
			.replace("\"", "&quot;");
	}

	private static void deleteRecursively(Path path) {
		try (var stream = Files.walk(path)) {
			stream.sorted((a, b) -> b.compareTo(a))
				.forEach(p -> {
					try {
						Files.deleteIfExists(p);
					} catch (IOException ignored) {
						// best effort cleanup of temp files
					}
				});
		} catch (IOException ignored) {
			// best effort cleanup of temp files
		}
	}
}
