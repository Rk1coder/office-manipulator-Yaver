package com.officemanipulator.preview;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DoclingClientTest {
    @TempDir Path dir;

    @Test void sendsThePdfAndReturnsTheMarkdownOrNothing() throws Exception {
        var sent = new AtomicReference<String>();
        var status = new AtomicReference<>(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/convert/file", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] body = "{\"document\":{\"md_content\":\"## Rapor\"},\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Path pdf = Files.writeString(dir.resolve("a.pdf"), "%PDF-test");
            var client = new DoclingClient("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals(Optional.of("## Rapor"), client.markdown(pdf));
            assertTrue(sent.get().contains("name=\"files\"") && sent.get().contains("%PDF-test") && sent.get().contains("name=\"do_ocr\""));
            assertTrue(sent.get().contains("name=\"ocr_lang\"\r\n\r\ntr"), "Turkish OCR is asked for");
            status.set(500);
            assertEquals(Optional.empty(), client.markdown(pdf), "a failing service falls back");
            assertEquals(Optional.empty(), new DoclingClient("").markdown(pdf), "unset means off");
        } finally {
            server.stop(0);
        }
    }
}
