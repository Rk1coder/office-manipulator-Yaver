package com.officemanipulator.preview;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Optional OCR and layout reading through a docling-serve container (DOCLING_URL). Empty when it is not
 * configured or fails, so the caller keeps its own text extraction.
 */
@Component
public class DoclingClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DoclingClient.class);
    private final String url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).build();

    public DoclingClient(@Value("${app.docling.url:}") String url) {
        this.url = url.strip().replaceAll("/+$", "");
    }

    public boolean enabled() {
        return !url.isEmpty();
    }

    /** The PDF as markdown (headings, tables, text read from scans). */
    public Optional<String> markdown(Path pdf) {
        if (!enabled()) return Optional.empty();
        try {
            String boundary = "docling-" + UUID.randomUUID();
            StringBuilder fields = new StringBuilder();
            // The default engine drops Turkish letters (İ, ı, ş); EasyOCR with these languages reads them.
            // shortcut: fixed to Turkish + English, make it a setting when another language is needed.
            for (String[] field : List.of(new String[]{"to_formats", "md"}, new String[]{"do_ocr", "true"},
                    new String[]{"ocr_engine", "easyocr"}, new String[]{"ocr_lang", "tr"}, new String[]{"ocr_lang", "en"},
                    new String[]{"image_export_mode", "placeholder"}))
                fields.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(field[0])
                        .append("\"\r\n\r\n").append(field[1]).append("\r\n");
            fields.append("--").append(boundary)
                    .append("\r\nContent-Disposition: form-data; name=\"files\"; filename=\"source.pdf\"\r\nContent-Type: application/pdf\r\n\r\n");
            var body = HttpRequest.BodyPublishers.concat(
                    HttpRequest.BodyPublishers.ofString(fields.toString(), StandardCharsets.UTF_8),
                    HttpRequest.BodyPublishers.ofFile(pdf),
                    HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
            // OCR of a long scan on CPU takes minutes.
            var request = HttpRequest.newBuilder(URI.create(url + "/v1/convert/file")).timeout(Duration.ofMinutes(10))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
            String markdown = new ObjectMapper().readTree(response.body()).path("document").path("md_content").asText("").strip();
            return markdown.isEmpty() ? Optional.empty() : Optional.of(markdown);
        } catch (IOException e) {
            log.warn("Docling could not read {}; using the built-in text extraction: {}", Files.exists(pdf) ? pdf.getFileName() : pdf, e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
