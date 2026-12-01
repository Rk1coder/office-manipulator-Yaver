package com.officemanipulator.service;

import com.officemanipulator.preview.ChartData;
import com.officemanipulator.preview.PreviewService;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGraphicFrame;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RebuildTest {
    @TempDir Path dir;
    private final DirectPatchService service = new DirectPatchService();

    /** A pptxgenjs deck: picture cover, bar chart slide, pie chart slide; its chart workbooks make POI's importContent fail. */
    private Path deck() throws Exception {
        Path file = dir.resolve("deck.pptx");
        try (var in = getClass().getResourceAsStream("/template/chart-deck.pptx")) { Files.copy(in, file); }
        return file;
    }

    @Test void slidesAreCopiedInAnyOrderWithTheirOwnCharts() throws Exception {
        Path out = dir.resolve("out.pptx");
        service.rebuild(deck(), out, "pptx", List.of(0, 1, 1, 2, 0), null);

        try (var pptx = new XMLSlideShow(Files.newInputStream(out))) {
            var slides = pptx.getSlides();
            assertEquals(5, slides.size());
            assertEquals(1, slides.get(0).getShapes().stream().filter(s -> s instanceof org.apache.poi.xslf.usermodel.XSLFPictureShape).count(), "cover keeps its picture");
            assertEquals(List.of("Q1", "Q2", "Q3", "Q4"), categories(slides.get(1)));
            assertEquals(List.of("Marmara", "Ege", "İç Anadolu"), categories(slides.get(3)));
            // Each copy owns its chart: writing one leaves the other.
            ChartData.write(chart(slides.get(2)), Map.of("categories", List.of("Ocak", "Şubat"),
                    "series", List.of(Map.of("title", "Gelir", "values", List.of("1.250", "2,5")))));
            try (var o = Files.newOutputStream(out)) { pptx.write(o); }
        }
        try (var pptx = new XMLSlideShow(Files.newInputStream(out))) {
            assertEquals(List.of("Q1", "Q2", "Q3", "Q4"), categories(pptx.getSlides().get(1)));
            var written = PreviewService.charts(pptx.getSlides().get(2)).getFirst();
            assertEquals(List.of("Ocak", "Şubat"), written.get("categories"));
            assertEquals(Map.of("title", "Gelir", "values", List.of("1250", "2.5")), ((List<?>) written.get("series")).getFirst());
            String xml = chart(pptx.getSlides().get(2)).getCTChartSpace().xmlText();
            assertTrue(xml.contains("Sheet1!$A$2:$A$3"), "the range follows the new data length");
            assertFalse(xml.contains("<c:v>Gelir</c:v><c:strRef>"), "the title stays a single, valid value");
        }
    }

    @Test void chartNumbersReadBothSeparatorStyles() {
        assertEquals(1250.0, ChartData.number("1.250"));
        assertEquals(1250.5, ChartData.number("1,250.5"));
        assertEquals(1250.5, ChartData.number("1.250,5"));
        assertEquals(12.5, ChartData.number("12,5"));
        assertEquals(0.125, ChartData.number("0.125"));
        assertEquals(30.0, ChartData.number("%30"));
        assertNull(ChartData.number(""));
        assertThrows(IllegalArgumentException.class, () -> ChartData.number("-"));
        assertEquals("Sheet1!$B$2:$B$6", ChartData.resize("Sheet1!$B$2:$B$4", 5));
        assertEquals("Sheet1!$B$1:$C$1", ChartData.resize("Sheet1!$B$1:$E$1", 2));
    }

    @Test void wordBodyIsRebuiltFromCopiesOfItsBlocks() throws Exception {
        Path file = dir.resolve("doc.docx");
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(file)) {
            doc.createHeader(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT).createParagraph().createRun().setText("Kurum");
            var title = doc.createParagraph(); title.setStyle("Heading1"); title.createRun().setText("Başlık");
            doc.createParagraph(); // spacing travels with the next block
            var text = doc.createParagraph(); text.createRun().setText("Metin");
            text.getCTP().addNewBookmarkStart().setName("m");
            var table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("A");
            doc.createParagraph().createRun().setText("Son");
            doc.write(out);
        }
        Path out = dir.resolve("out.docx");
        service.rebuild(file, out, "docx", List.of(0, 1, 1, 2, 0, 1), java.util.Arrays.asList(null, null, null, 4, null, null));

        try (var doc = new XWPFDocument(Files.newInputStream(out))) {
            var texts = doc.getParagraphs().stream().map(p -> p.getText()).filter(t -> !t.isEmpty()).toList();
            assertEquals(List.of("Başlık", "Metin", "Metin", "Başlık", "Metin"), texts);
            assertEquals("Heading1", doc.getParagraphs().stream().filter(p -> p.getText().equals("Başlık")).toList().get(1).getStyle());
            assertEquals(1, doc.getTables().size());
            assertEquals(4, doc.getTables().getFirst().getRows().size());
            assertEquals("Kurum", doc.getHeaderList().getFirst().getText().trim(), "header kept");
            assertEquals(1, doc.getDocument().getBody().xmlText().split("bookmarkStart", -1).length - 1, "a repeated block drops its bookmark");
        }
    }

    private static XSLFGraphicFrame frame(org.apache.poi.xslf.usermodel.XSLFSlide slide) {
        return slide.getShapes().stream().filter(s -> s instanceof XSLFGraphicFrame f && f.hasChart()).map(s -> (XSLFGraphicFrame) s).findFirst().orElseThrow();
    }

    private static org.apache.poi.xslf.usermodel.XSLFChart chart(org.apache.poi.xslf.usermodel.XSLFSlide slide) {
        return frame(slide).getChart();
    }

    private static List<?> categories(org.apache.poi.xslf.usermodel.XSLFSlide slide) {
        return (List<?>) PreviewService.charts(slide).getFirst().get("categories");
    }
}
