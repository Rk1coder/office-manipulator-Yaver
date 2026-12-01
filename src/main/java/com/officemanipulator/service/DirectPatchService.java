package com.officemanipulator.service;

import com.officemanipulator.preview.PreviewData;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Edits an already-generated DOCX/PPTX/CSV file in place with POI/Commons-CSV instead of
 * asking Claude to rewrite the whole document. Only safe when the WYSIWYG patch keeps the
 * same structure (same block/slide count) as the original — pure text-value changes.
 * CSV rows and columns can change because every record is represented without formatting.
 * Unsupported edits fail explicitly so callers cannot silently lose document formatting.
 */
@Service
public class DirectPatchService {

    @SuppressWarnings("unchecked")
    public boolean canPatch(PreviewData original, Map<String, Object> patched) {
        Object typeObj = patched.get("type");
        if (!(typeObj instanceof String type) || !type.equals(original.type())) return false;
        try {
            return switch (type) {
                case "docx" -> canPatchDocx(original, (List<Map<String, Object>>) patched.get("blocks"));
                case "pptx" -> canPatchPptx(original, (List<Map<String, Object>>) patched.get("slides"));
                case "csv" -> canPatchCsv(original, (List<List<String>>) patched.get("csvRows"));
                case "xlsx" -> canPatchXlsx(original, (List<Map<String, Object>>) patched.get("sheets"));
                case "pdf" -> canPatchPdf(original, (List<String>) patched.get("lines"));
                default -> false;
            };
        } catch (ClassCastException | NullPointerException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private boolean canPatchDocx(PreviewData original, List<Map<String, Object>> newBlocks) {
        List<Map<String, Object>> oldBlocks = original.blocks();
        if (newBlocks == null || oldBlocks == null || newBlocks.size() != oldBlocks.size()) return false;
        for (int i = 0; i < oldBlocks.size(); i++) {
            String oldType = String.valueOf(oldBlocks.get(i).get("type"));
            String newType = String.valueOf(newBlocks.get(i).get("type"));
            if (!oldType.equals(newType)) return false;
            if (!"table".equals(oldType) && !(newBlocks.get(i).get("text") instanceof String)) return false;
            if ("table".equals(oldType)) {
                List<List<String>> oldRows = (List<List<String>>) oldBlocks.get(i).get("rows");
                List<List<String>> newRows = (List<List<String>>) newBlocks.get(i).get("rows");
                if (!sameShape(oldRows, newRows)) return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private boolean canPatchPptx(PreviewData original, List<Map<String, Object>> newSlides) {
        List<Map<String, Object>> oldSlides = original.slides();
        if (newSlides == null || oldSlides == null || newSlides.size() != oldSlides.size()) return false;
        for (int i = 0; i < oldSlides.size(); i++) {
            if (!(newSlides.get(i).get("title") instanceof String) || !(newSlides.get(i).get("notes") instanceof String)) return false;
            List<String> oldBullets = (List<String>) oldSlides.get(i).get("bullets");
            List<String> newBullets = (List<String>) newSlides.get(i).get("bullets");
            if (newBullets == null || newBullets.stream().anyMatch(v -> !(v instanceof String))) return false;
            int oldCount = oldBullets == null ? 0 : oldBullets.size();
            int newCount = newBullets == null ? 0 : newBullets.size();
            if (oldCount != newCount) return false;
            if ((oldSlides.get(i).get("table") != null) != (newSlides.get(i).get("table") != null)) return false;
            if (oldSlides.get(i).get("table") != null && !sameShape((List<List<String>>) oldSlides.get(i).get("table"),
                    (List<List<String>>) newSlides.get(i).get("table"))) return false;
            if (!sameCharts((List<Map<String, Object>>) oldSlides.get(i).get("charts"), (List<Map<String, Object>>) newSlides.get(i).get("charts"))) return false;
        }
        return true;
    }

    /** Same number of charts, categories, series and values, all text. */
    @SuppressWarnings("unchecked")
    private boolean sameCharts(List<Map<String, Object>> a, List<Map<String, Object>> b) {
        if (a == null || b == null) return a == b;
        if (a.size() != b.size()) return false;
        for (int c = 0; c < a.size(); c++) {
            var oldSeries = (List<Map<String, Object>>) a.get(c).get("series");
            var newSeries = (List<Map<String, Object>>) b.get(c).get("series");
            List<?> oldCategories = (List<?>) a.get(c).get("categories"), newCategories = (List<?>) b.get(c).get("categories");
            if (newSeries == null || newCategories == null || oldSeries.size() != newSeries.size() || oldCategories.size() != newCategories.size()
                    || newCategories.stream().anyMatch(v -> !(v instanceof String))) return false;
            for (int s = 0; s < oldSeries.size(); s++) {
                List<?> oldValues = (List<?>) oldSeries.get(s).get("values"), newValues = (List<?>) newSeries.get(s).get("values");
                if (!(newSeries.get(s).get("title") instanceof String) || newValues == null || oldValues.size() != newValues.size()
                        || newValues.stream().anyMatch(v -> !(v instanceof String))) return false;
            }
        }
        return true;
    }

    private boolean canPatchCsv(PreviewData original, List<List<String>> newRows) {
        if (newRows == null || newRows.isEmpty() || newRows.getFirst().isEmpty()) return false;
        int columns = newRows.getFirst().size();
        return newRows.stream().allMatch(row -> row != null && row.size() == columns
                && row.stream().allMatch(v -> v instanceof String));
    }

    @SuppressWarnings("unchecked")
    private boolean canPatchXlsx(PreviewData original, List<Map<String, Object>> sheets) {
        if (sheets == null || original.sheets() == null || sheets.size() != original.sheets().size()) return false;
        for (int i = 0; i < sheets.size(); i++) {
            if (!java.util.Objects.equals(sheets.get(i).get("name"), original.sheets().get(i).get("name"))
                    || !sameShape((List<List<String>>) original.sheets().get(i).get("rows"),
                                  (List<List<String>>) sheets.get(i).get("rows"))) return false;
        }
        return true;
    }

    /** PDF no-op saves are exact copies. Changed PDF text needs explicit regeneration. */
    private boolean canPatchPdf(PreviewData original, List<String> newLines) {
        return java.util.Objects.equals(original.lines(), newLines);
    }

    private boolean sameShape(List<List<String>> a, List<List<String>> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).size() != b.get(i).size() || b.get(i).stream().anyMatch(v -> !(v instanceof String))) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public void applyPatch(Path originalFilePath, Path outputPath, String type, Map<String, Object> patched) throws IOException {
        var sourceJob = new com.officemanipulator.domain.Job();
        sourceJob.setFilePath(originalFilePath.toString());
        sourceJob.setFormat(com.officemanipulator.domain.OutputFormat.valueOf(type.toUpperCase(java.util.Locale.ROOT)));
        PreviewData source = new com.officemanipulator.preview.PreviewService().extract(sourceJob);
        if (!canPatch(source, patched)) throw new IllegalArgumentException("Belge yapısı değiştirilmiş; biçim korunarak kaydedilemiyor.");
        Object oldContent = switch (type) {
            case "docx" -> source.blocks(); case "pptx" -> source.slides();
            case "csv" -> source.csvRows(); case "xlsx" -> source.sheets();
            default -> source.lines();
        };
        String key = switch (type) { case "docx" -> "blocks"; case "pptx" -> "slides";
            case "csv" -> "csvRows"; case "xlsx" -> "sheets"; default -> "lines"; };
        if (java.util.Objects.equals(oldContent, patched.get(key))) {
            Files.createDirectories(outputPath.toAbsolutePath().getParent());
            Files.copy(originalFilePath, outputPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        switch (type) {
            case "docx" -> patchDocx(originalFilePath, outputPath, (List<Map<String, Object>>) patched.get("blocks"));
            case "pptx" -> patchPptx(originalFilePath, outputPath, (List<Map<String, Object>>) patched.get("slides"));
            case "csv" -> patchCsv(originalFilePath, outputPath, (List<List<String>>) patched.get("csvRows"));
            case "xlsx" -> patchXlsx(originalFilePath, outputPath, (List<Map<String, Object>>) patched.get("sheets"));
            default -> throw new IllegalArgumentException("Unsupported type for direct patch: " + type);
        }
    }

    @SuppressWarnings("unchecked")
    private void patchDocx(Path originalFilePath, Path outputPath, List<Map<String, Object>> newBlocks) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(Files.newInputStream(originalFilePath))) {
            int blockIdx = 0;
            for (IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph para) {
                    if (para.getText().trim().isEmpty()) continue;
                    if (blockIdx >= newBlocks.size()) break;
                    setParagraphText(para, String.valueOf(newBlocks.get(blockIdx).get("text")));
                    blockIdx++;
                } else if (el instanceof XWPFTable table) {
                    if (blockIdx >= newBlocks.size()) break;
                    List<List<String>> newRows = (List<List<String>>) newBlocks.get(blockIdx).get("rows");
                    if (newRows != null) {
                        List<XWPFTableRow> rows = table.getRows();
                        for (int r = 0; r < rows.size() && r < newRows.size(); r++) {
                            List<XWPFTableCell> cells = rows.get(r).getTableCells();
                            List<String> newCells = newRows.get(r);
                            for (int c = 0; c < cells.size() && c < newCells.size(); c++) {
                                setCellText(cells.get(c), newCells.get(c));
                            }
                        }
                    }
                    blockIdx++;
                }
            }
            Files.createDirectories(outputPath.getParent());
            try (OutputStream os = Files.newOutputStream(outputPath)) {
                doc.write(os);
            }
        }
    }

    private void setParagraphText(XWPFParagraph para, String newText) {
        if (para.getText().trim().equals(newText)) return;
        List<XWPFRun> runs = para.getRuns();
        if (newText.contains("\n") || newText.contains("\r") || newText.contains("\t"))
            throw new IllegalArgumentException("Satır sonu veya sekme içeren paragraf değişikliği desteklenmiyor.");
        if (!para.getText().equals(runs.stream().map(XWPFRun::text).collect(java.util.stream.Collectors.joining())))
            throw new IllegalArgumentException("Karmaşık paragraf içeriği biçim korunarak değiştirilemiyor.");
        for (var run : runs) {
            var children = run.getCTR().getDomNode().getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                String name = children.item(i).getLocalName();
                if (!"t".equals(name) && !"rPr".equals(name))
                    throw new IllegalArgumentException("Alan, sekme, satır sonu veya nesne içeren paragraf değişikliği desteklenmiyor.");
            }
        }
        if (runs.isEmpty()) {
            para.createRun().setText(newText);
            return;
        }
        var replacements = StyledText.replace(runs.stream().map(XWPFRun::text).toList(), newText);
        for (int i = 0; i < runs.size(); i++) {
            var run = runs.get(i);
            if (run.text().equals(replacements.get(i))) continue;
            // Keep rPr and non-text objects (drawings), replace text nodes only.
            while (run.getCTR().sizeOfTArray() > 0) run.getCTR().removeT(0);
            run.setText(replacements.get(i));
        }
    }

    private void setCellText(XWPFTableCell cell, String newText) {
        if (cell.getText().trim().equals(newText)) return;
        List<XWPFParagraph> paras = cell.getParagraphs();
        if (paras.isEmpty()) {
            cell.setText(newText);
            return;
        }
        if (paras.size() != 1 || !cell.getTables().isEmpty())
            throw new IllegalArgumentException("Çok paragraflı veya iç içe tablo hücresi biçim korunarak değiştirilemiyor.");
        setParagraphText(paras.get(0), newText);
    }

    @SuppressWarnings("unchecked")
    private void patchPptx(Path originalFilePath, Path outputPath, List<Map<String, Object>> newSlides) throws IOException {
        try (XMLSlideShow pptx = new XMLSlideShow(Files.newInputStream(originalFilePath))) {
            List<XSLFSlide> slides = pptx.getSlides();
            for (int i = 0; i < slides.size() && i < newSlides.size(); i++) {
                Map<String, Object> newSlide = newSlides.get(i);
                String newTitle = String.valueOf(newSlide.getOrDefault("title", ""));
                List<String> newBullets = (List<String>) newSlide.get("bullets");
                String newNotes = String.valueOf(newSlide.getOrDefault("notes", ""));

                XSLFSlide slide = slides.get(i);
                var newCharts = (List<Map<String, Object>>) newSlide.get("charts");
                if (newCharts != null) {
                    int c = 0;
                    for (XSLFShape shape : slide.getShapes())
                        if (shape instanceof XSLFGraphicFrame frame && frame.hasChart()) {
                            var old = com.officemanipulator.preview.ChartData.read(frame.getChart());
                            if (old == null) continue; // unreadable charts are not in the preview either
                            var wanted = newCharts.get(c++);
                            if (!old.equals(wanted)) com.officemanipulator.preview.ChartData.write(frame.getChart(), wanted);
                        }
                }
                List<List<String>> tableRows = (List<List<String>>) newSlide.get("table");
                int tableRowIndex = 0;
                if (tableRows != null) {
                    for (var shape : slide.getShapes()) if (shape instanceof XSLFTable table) {
                        for (var row : table.getRows()) {
                            var values = tableRows.get(tableRowIndex++);
                            for (int c = 0; c < row.getCells().size(); c++) setTextShapeText(row.getCells().get(c), values.get(c));
                        }
                    }
                }

                // Mirror PreviewService.extractPptx: find the (last) explicitly-named title shape,
                // all other non-empty text shapes contribute lines to the flat "bullets" sequence.
                XSLFTextShape titleShape = null;
                List<XSLFTextShape> contentShapes = new java.util.ArrayList<>();
                for (XSLFShape shape : slide.getShapes()) {
                    if (!(shape instanceof XSLFTextShape ts)) continue;
                    if (ts.getText().trim().isEmpty()) continue;
                    boolean isTitleShape = ts.getShapeName() != null
                            && (ts.getShapeName().toLowerCase().contains("title") || ts.getShapeName().equals("1"));
                    if (isTitleShape) titleShape = ts;
                    else contentShapes.add(ts);
                }

                // If there's no explicitly-named title shape, extraction falls back to treating the
                // first bullet line as the title — so the title we write back must be re-inserted as
                // the first element of the flat sequence before redistributing it across shapes.
                List<String> toDistribute;
                if (titleShape != null) {
                    setTextShapeText(titleShape, newTitle);
                    toDistribute = newBullets != null ? newBullets : List.of();
                } else {
                    toDistribute = new java.util.ArrayList<>();
                    toDistribute.add(newTitle);
                    if (newBullets != null) toDistribute.addAll(newBullets);
                }

                int consumed = 0;
                for (XSLFTextShape ts : contentShapes) {
                    var oldLines = java.util.Arrays.stream(ts.getText().trim().split("\n"))
                            .map(String::trim).filter(line -> !line.isEmpty()).toList();
                    int end = consumed + oldLines.size();
                    if (end > toDistribute.size()) throw new IllegalArgumentException("Slayt metin eşlemesi değişmiş.");
                    var values = toDistribute.subList(consumed, end);
                    if (!oldLines.equals(values)) setTextShapeText(ts, String.join("\n", values));
                    consumed = end;
                }
                var noteShapes = slide.getNotes() == null ? List.<XSLFTextShape>of() :
                        java.util.Arrays.stream(slide.getNotes().getPlaceholders())
                                .filter(ts -> !ts.getText().trim().isEmpty() && !ts.getText().trim().matches("\\d+"))
                                .toList();
                String oldNotes = noteShapes.stream().map(ts -> ts.getText().trim()).collect(java.util.stream.Collectors.joining()).trim();
                if (!oldNotes.equals(newNotes)) {
                    if (noteShapes.size() != 1)
                        throw new IllegalArgumentException("Not yapısı biçim korunarak değiştirilemiyor.");
                    setTextShapeText(noteShapes.getFirst(), newNotes);
                }
            }
            Files.createDirectories(outputPath.getParent());
            try (OutputStream os = Files.newOutputStream(outputPath)) {
                pptx.write(os);
            }
        }
    }

    private void setTextShapeText(XSLFTextShape shape, String newText) {
        if (shape.getText().trim().equals(newText)) return;
        String[] lines = newText.split("\n", -1);
        var paragraphs = shape.getTextParagraphs();
        if (paragraphs.size() != lines.length) {
            throw new IllegalArgumentException("Bu değişiklik metin paragraf yapısını değiştiriyor; mevcut biçim korunarak uygulanamadı.");
        }
        for (int p = 0; p < lines.length; p++) {
            var runs = paragraphs.get(p).getTextRuns();
            if (runs.isEmpty()) { paragraphs.get(p).addNewTextRun().setText(lines[p]); continue; }
            var replacements = StyledText.replace(runs.stream().map(XSLFTextRun::getRawText).toList(), lines[p]);
            for (int r = 0; r < runs.size(); r++) if (!runs.get(r).getRawText().equals(replacements.get(r))) runs.get(r).setText(replacements.get(r));
        }
    }

    private void patchCsv(Path original, Path outputPath, List<List<String>> rows) throws IOException {
        Files.createDirectories(outputPath.getParent());
        String source = Files.readString(original, StandardCharsets.UTF_8);
        try (Writer w = Files.newBufferedWriter(outputPath, StandardCharsets.UTF_8)) {
            if (source.startsWith("\uFEFF")) w.write("\uFEFF");
            try (CSVPrinter printer = new CSVPrinter(w, CSVFormat.EXCEL.builder()
                    .setRecordSeparator(source.contains("\r\n") ? "\r\n" : "\n")
                    .setDelimiter(com.officemanipulator.preview.CsvSupport.delimiter(source)).build())) {
                for (List<String> row : rows) printer.printRecord(row);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void patchXlsx(Path original, Path output, List<Map<String, Object>> sheets) throws IOException {
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(Files.newInputStream(original))) {
            var formatter = new org.apache.poi.ss.usermodel.DataFormatter(java.util.Locale.ROOT);
            for (int i = 0; i < sheets.size(); i++) {
                var sheet = wb.getSheetAt(i); var rows = (List<List<String>>) sheets.get(i).get("rows");
                for (int r = 0; r < rows.size(); r++) for (int c = 0; c < rows.get(r).size(); c++) {
                    var row = sheet.getRow(r); var cell = row == null ? null : row.getCell(c);
                    String old = cell == null ? "" : cell.getCellType() == org.apache.poi.ss.usermodel.CellType.FORMULA
                            ? "=" + cell.getCellFormula() : formatter.formatCellValue(cell);
                    String value = rows.get(r).get(c);
                    if (old.equals(value)) continue;
                    if (cell != null && cell.isPartOfArrayFormulaGroup())
                        throw new IllegalArgumentException("Dizi formülünün tek hücresi değiştirilemez.");
                    if (row == null) row = sheet.createRow(r);
                    if (cell == null) cell = row.createCell(c);
                    if (value.startsWith("=")) cell.setCellFormula(value.substring(1));
                    else if (cell.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC && value.matches("-?\\d+(\\.\\d+)?")) cell.setCellValue(Double.parseDouble(value));
                    else { cell.setBlank(); cell.setCellValue(value); }
                }
            }
            wb.setForceFormulaRecalculation(true);
            Files.createDirectories(output.getParent());
            try (var os = Files.newOutputStream(output)) { wb.write(os); }
        }
    }


    /** "slides/{s}/image/{k}" → where the k-th picture of slide s sits; empty for anything but PPTX. */
    public Map<String, String> pictures(Path file, String type) throws IOException {
        Map<String, String> pictures = new java.util.LinkedHashMap<>();
        if (!"pptx".equals(type)) return pictures;
        try (var in = Files.newInputStream(file); var pptx = new XMLSlideShow(in)) {
            var slides = pptx.getSlides();
            for (int s = 0; s < slides.size(); s++) {
                int k = 0;
                for (XSLFShape shape : slides.get(s).getShapes())
                    if (shape instanceof XSLFPictureShape) pictures.put("slides/" + s + "/image/" + k++, "picture on slide " + (s + 1));
            }
        }
        return pictures;
    }

    /**
     * Swaps the pictures named by {@link #pictures} ids for new PNGs, in place. Each new picture keeps
     * the old frame (position, size, effects) and is centre-cropped to it instead of being stretched.
     */
    public void replacePictures(Path file, Map<String, Path> replacements) throws IOException {
        if (replacements.isEmpty()) return;
        XMLSlideShow pptx;
        try (var in = Files.newInputStream(file)) { pptx = new XMLSlideShow(in); }
        try (pptx) {
            var slides = pptx.getSlides();
            for (var entry : replacements.entrySet()) {
                String[] id = entry.getKey().split("/");
                XSLFSlide slide = slides.get(Integer.parseInt(id[1]));
                var picture = (XSLFPictureShape) slide.getShapes().stream().filter(XSLFPictureShape.class::isInstance)
                        .skip(Integer.parseInt(id[3])).findFirst().orElseThrow(() -> new IllegalArgumentException("Bilinmeyen resim: " + entry.getKey()));
                var data = addCompact(pptx, Files.readAllBytes(entry.getValue()));
                var fill = ((org.openxmlformats.schemas.presentationml.x2006.main.CTPicture) picture.getXmlObject()).getBlipFill();
                fill.getBlip().setEmbed(slide.addRelation(null, XSLFRelation.IMAGES, data).getRelationship().getId());
                if (fill.isSetSrcRect()) fill.unsetSrcRect();
                var size = data.getImageDimension();
                var frame = picture.getAnchor();
                double keep = (frame.getWidth() / frame.getHeight()) / ((double) size.width / size.height);
                var crop = fill.addNewSrcRect();
                int cut = (int) Math.round((1 - Math.min(keep, 1 / keep)) / 2 * 100_000);
                if (keep < 1) { crop.setL(cut); crop.setR(cut); } else { crop.setT(cut); crop.setB(cut); }
            }
            try (OutputStream os = Files.newOutputStream(file)) { pptx.write(os); }
        }
    }

    /**
     * Generated photos come as 2-3 MB PNGs; without transparency they are stored as JPEG (about a
     * tenth of the size, no visible loss at slide size). Anything else stays PNG.
     */
    private static XSLFPictureData addCompact(XMLSlideShow pptx, byte[] png) throws IOException {
        var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
        if (image == null || image.getColorModel().hasAlpha())
            return pptx.addPicture(png, org.apache.poi.sl.usermodel.PictureData.PictureType.PNG);
        var rgb = new java.awt.image.BufferedImage(image.getWidth(), image.getHeight(), java.awt.image.BufferedImage.TYPE_INT_RGB);
        rgb.createGraphics().drawImage(image, 0, 0, null);
        var writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
        var params = writer.getDefaultWriteParam();
        params.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
        params.setCompressionQuality(0.85f);
        var out = new java.io.ByteArrayOutputStream();
        try (var stream = javax.imageio.ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(null, new javax.imageio.IIOImage(rgb, null, null), params);
        } finally {
            writer.dispose();
        }
        return pptx.addPicture(out.toByteArray(), org.apache.poi.sl.usermodel.PictureData.PictureType.JPEG);
    }

    /**
     * Rebuilds {@code original} into {@code output} from copies of its own units, in {@code order} (0-based
     * template slide / block indices; repeats allowed, unlisted units dropped). Everything a unit carries
     * comes along — design, pictures, charts, numbering — so new content keeps the template's look whatever
     * its length. For a DOCX table, {@code rowCounts} (same length as order, null = keep) sets its row count:
     * extra rows copy the last one. The copies still hold the template's text; the caller patches it.
     */
    public void rebuild(Path original, Path output, String type, List<Integer> order, List<Integer> rowCounts) throws IOException {
        if (order.isEmpty()) throw new IllegalArgumentException("Yeni belge için en az bir sayfa gerekir.");
        Files.createDirectories(output.toAbsolutePath().getParent());
        switch (type) {
            case "pptx" -> rebuildSlides(original, output, order);
            case "docx" -> rebuildDocx(original, output, order, rowCounts);
            default -> throw new IllegalArgumentException("Bu biçim şablondan yeniden kurulamıyor: " + type);
        }
    }

    private void rebuildSlides(Path original, Path output, List<Integer> order) throws IOException {
        try (var deck = new XMLSlideShow(Files.newInputStream(original))) {
            List<XSLFSlide> originals = List.copyOf(deck.getSlides());
            for (int index : order) {
                if (index < 0 || index >= originals.size()) throw new IllegalArgumentException("Böyle bir slayt yok: " + (index + 1));
                copySlide(deck, originals.get(index));
            }
            for (XSLFSlide slide : originals) deck.removeSlide(deck.getSlides().indexOf(slide));
            try (OutputStream os = Files.newOutputStream(output)) { deck.write(os); }
        }
    }

    /**
     * Copies a slide at the package level: its XML, and relationships to the same pictures, media and
     * embedded objects, while each chart gets its own byte-for-byte copy (so it can take new data). POI's
     * importContent is not used: it reloads and re-saves chart workbooks and fails on some real files.
     */
    private static void copySlide(XMLSlideShow deck, XSLFSlide source) throws IOException {
        XSLFSlide copy = deck.createSlide(source.getSlideLayout());
        var from = source.getPackagePart();
        var to = copy.getPackagePart();
        Map<String, String> ids = new java.util.HashMap<>();
        try {
            int n = 0;
            for (var rel : from.getRelationships()) {
                String type = rel.getRelationshipType();
                if (type.equals(XSLFRelation.SLIDE_LAYOUT.getRelation()) || type.equals(XSLFRelation.NOTES.getRelation())) continue;
                String id = "rIdT" + (++n); // fresh ids: the copy's own layout relationship already took one
                ids.put(rel.getId(), id);
                if (rel.getTargetMode() == org.apache.poi.openxml4j.opc.TargetMode.EXTERNAL) {
                    to.addExternalRelationship(rel.getTargetURI().toString(), type, id);
                    continue;
                }
                var target = from.getRelatedPart(rel);
                if (type.equals(XSLFRelation.CHART.getRelation())) target = copyPart(deck.getPackage(), target);
                to.addRelationship(target.getPartName(), org.apache.poi.openxml4j.opc.TargetMode.INTERNAL, type, id);
            }
        } catch (org.apache.poi.openxml4j.exceptions.InvalidFormatException e) {
            throw new IOException("Slayt kopyalanamadı: " + e.getMessage(), e);
        }
        copy.getXmlObject().set(source.getXmlObject());
        try (var cursor = copy.getXmlObject().newCursor()) {
            while (cursor.hasNextToken()) {
                if (!cursor.toNextToken().isAttr()) continue;
                if (!"http://schemas.openxmlformats.org/officeDocument/2006/relationships".equals(cursor.getName().getNamespaceURI())) continue;
                String renamed = ids.get(cursor.getTextValue());
                if (renamed != null) cursor.setTextValue(renamed);
            }
        }
    }

    /** A copy of {@code part} and, recursively, the parts it owns (a chart's workbook, style, colors) under unused names. */
    private static org.apache.poi.openxml4j.opc.PackagePart copyPart(org.apache.poi.openxml4j.opc.OPCPackage pkg,
            org.apache.poi.openxml4j.opc.PackagePart part) throws org.apache.poi.openxml4j.exceptions.InvalidFormatException, IOException {
        String name = part.getPartName().getName();
        int dot = name.lastIndexOf('.');
        String template = name.substring(0, dot).replaceAll("\\d+$", "") + "#" + name.substring(dot);
        var copyName = org.apache.poi.openxml4j.opc.PackagingURIHelper.createPartName(template.replace("#", String.valueOf(pkg.getUnusedPartIndex(template))));
        var copy = pkg.createPart(copyName, part.getContentType());
        try (var in = part.getInputStream(); var out = copy.getOutputStream()) { in.transferTo(out); }
        for (var rel : part.getRelationships()) {
            if (rel.getTargetMode() == org.apache.poi.openxml4j.opc.TargetMode.EXTERNAL)
                copy.addExternalRelationship(rel.getTargetURI().toString(), rel.getRelationshipType(), rel.getId());
            else
                copy.addRelationship(copyPart(pkg, part.getRelatedPart(rel)).getPartName(),
                        org.apache.poi.openxml4j.opc.TargetMode.INTERNAL, rel.getRelationshipType(), rel.getId());
        }
        return copy;
    }

    /**
     * Body elements with no text (spacing, a picture-only paragraph) travel with the block after them,
     * so a cover picture stays above its title. Elements after the last block stay at the end.
     */
    private void rebuildDocx(Path original, Path output, List<Integer> order, List<Integer> rowCounts) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(Files.newInputStream(original))) {
            List<List<org.apache.xmlbeans.XmlObject>> units = new java.util.ArrayList<>();
            List<org.apache.xmlbeans.XmlObject> pending = new java.util.ArrayList<>();
            List<org.apache.xmlbeans.XmlObject> all = new java.util.ArrayList<>();
            for (IBodyElement el : doc.getBodyElements()) {
                org.apache.xmlbeans.XmlObject xml = el instanceof XWPFParagraph p ? p.getCTP()
                        : el instanceof XWPFTable t ? t.getCTTbl() : null;
                if (xml == null) continue; // content controls etc. stay where they are
                pending.add(xml);
                all.add(xml);
                // Same rule as PreviewService.extractDocx: a block is a paragraph with text or a table with rows.
                boolean block = el instanceof XWPFParagraph p ? !p.getText().trim().isEmpty() : !((XWPFTable) el).getRows().isEmpty();
                if (block) { units.add(pending); pending = new java.util.ArrayList<>(); }
            }
            var body = doc.getDocument().getBody();
            try (var end = body.newCursor()) {
                // New content goes before the final section properties (page size, margins, header links).
                if (body.isSetSectPr()) { end.toChild(new javax.xml.namespace.QName(
                        "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "sectPr")); }
                else end.toEndToken();
                java.util.Set<Integer> used = new java.util.HashSet<>();
                for (int i = 0; i < order.size(); i++) {
                    int index = order.get(i);
                    if (index < 0 || index >= units.size()) throw new IllegalArgumentException("Böyle bir blok yok: " + index);
                    boolean again = !used.add(index);
                    for (var xml : units.get(index)) {
                        try (var from = xml.newCursor()) { from.copyXml(end); }
                    }
                    try (var last = end.newCursor()) {
                        last.toPrevSibling(); // the copy of the unit's block itself
                        var copied = last.getObject();
                        if (copied instanceof org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl table
                                && rowCounts != null && rowCounts.get(i) != null) resizeRows(table, rowCounts.get(i));
                        // A unit used twice would repeat bookmark ids, which Word reports as damaged content.
                        if (again) removeBookmarks(units.get(index).size(), last);
                    }
                }
                for (var xml : pending) {
                    try (var from = xml.newCursor()) { from.copyXml(end); }
                }
            }
            for (var xml : all) {
                try (var cursor = xml.newCursor()) { cursor.removeXml(); }
            }
            try (OutputStream os = Files.newOutputStream(output)) { doc.write(os); }
        }
    }

    private static void resizeRows(org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl table, int rows) {
        if (rows < 1) throw new IllegalArgumentException("Tabloda en az bir satır olmalı.");
        while (table.sizeOfTrArray() > rows) table.removeTr(table.sizeOfTrArray() - 1);
        while (table.sizeOfTrArray() < rows) {
            try (var last = table.getTrArray(table.sizeOfTrArray() - 1).newCursor(); var after = table.getTrArray(table.sizeOfTrArray() - 1).newCursor()) {
                after.toEndToken();
                after.toNextToken(); // just after the last row
                last.copyXml(after);
            }
        }
    }

    /** Removes bookmark starts/ends from the {@code count} elements ending at {@code last}. */
    private static void removeBookmarks(int count, org.apache.xmlbeans.XmlCursor last) {
        try (var element = last.newCursor()) {
            for (int k = 0; k < count; k++) {
                var xml = element.getObject();
                for (String name : new String[]{"bookmarkStart", "bookmarkEnd"})
                    for (var mark : xml.selectPath("declare namespace w='http://schemas.openxmlformats.org/wordprocessingml/2006/main' .//w:" + name))
                        try (var c = mark.newCursor()) { c.removeXml(); }
                if (!element.toPrevSibling()) break;
            }
        }
    }

    /** 0-based indices of the slides that have a main text box for bullet lines. */
    public List<Integer> slidesWithBody(Path file) throws IOException {
        try (var pptx = new XMLSlideShow(Files.newInputStream(file))) {
            List<Integer> found = new java.util.ArrayList<>();
            for (int i = 0; i < pptx.getSlides().size(); i++) if (titleAndBody(pptx.getSlides().get(i)) != null) found.add(i);
            return found;
        }
    }

    /** Replaces the lines of the main text box of slide {@code index} (bullet style kept), e.g. when a copied slide needs more or fewer bullets. */
    public void fillSlideBody(Path file, int index, List<String> lines) throws IOException {
        XMLSlideShow pptx;
        try (var in = Files.newInputStream(file)) { pptx = new XMLSlideShow(in); }
        try (pptx) {
            var parts = titleAndBody(pptx.getSlides().get(index));
            if (parts == null) throw new IllegalArgumentException("Slaytta madde yazılacak metin kutusu yok: " + (index + 1));
            fillLines(parts[1], lines);
            try (OutputStream os = Files.newOutputStream(file)) { pptx.write(os); }
        }
    }

    /** A page the template edit adds: a heading plus bullet lines, placed after slide/block {@code after} (0-based) or, when -1, at the end. */
    public record NewPage(int after, String title, List<String> bullets) {}

    /**
     * Adds {@code pages} to {@code file} in place, styled like the document's own pages: a PPTX slide
     * is a copy of an existing title+text slide with its own text replaced (pictures, tables and other
     * text boxes dropped); DOCX paragraphs copy an existing heading's and list item's formatting.
     * Throws IllegalArgumentException when the document has nothing to copy the look from.
     */
    public void addPages(Path file, String type, List<NewPage> pages) throws IOException {
        if (pages.isEmpty()) return;
        switch (type) {
            case "pptx" -> addSlides(file, pages);
            case "docx" -> addDocxSections(file, pages);
            default -> throw new IllegalArgumentException("Bu biçime şablon korunarak sayfa eklenemiyor: " + type);
        }
    }

    private void addSlides(Path file, List<NewPage> pages) throws IOException {
        XMLSlideShow pptx;
        try (var in = Files.newInputStream(file)) { pptx = new XMLSlideShow(in); }
        try (pptx) {
            List<XSLFSlide> slides = pptx.getSlides();
            // The slide with the biggest text box under a title is the best model for a summary-style page.
            XSLFSlide model = null; double bestArea = 0;
            for (int i = slides.size() > 1 ? 1 : 0; i < slides.size(); i++) {
                var parts = titleAndBody(slides.get(i));
                if (parts == null) continue;
                double area = parts[1].getAnchor().getWidth() * parts[1].getAnchor().getHeight();
                if (area > bestArea) { bestArea = area; model = slides.get(i); }
            }
            if (model == null) throw new IllegalArgumentException("Örnek alınacak başlık + metin slaytı bulunamadı.");
            List<XSLFSlide> originals = List.copyOf(slides);
            Map<Integer, Integer> placedAfter = new java.util.HashMap<>();
            for (NewPage page : pages) {
                if (page.after() >= originals.size()) throw new IllegalArgumentException("Böyle bir slayt yok: " + (page.after() + 1));
                XSLFSlide copy = pptx.createSlide(model.getSlideLayout());
                copy.importContent(model);
                var parts = titleAndBody(copy);
                boolean pictureRemoved = false;
                for (XSLFShape shape : List.copyOf(copy.getShapes())) {
                    boolean extraText = shape instanceof XSLFTextShape ts && ts != parts[0] && ts != parts[1] && !ts.getText().isBlank();
                    boolean visual = shape instanceof XSLFPictureShape || shape instanceof XSLFGraphicFrame;
                    if (extraText || visual) copy.removeShape(shape);
                    pictureRemoved |= visual;
                }
                // The text sat beside a picture; without it, let the text use the title's width.
                if (pictureRemoved) {
                    var title = parts[0].getAnchor(); var body = parts[1].getAnchor();
                    parts[1].setAnchor(new java.awt.geom.Rectangle2D.Double(title.getX(), body.getY(), title.getWidth(), body.getHeight()));
                }
                fillLines(parts[0], List.of(page.title()));
                fillLines(parts[1], page.bullets().isEmpty() ? List.of("") : page.bullets());
                if (page.after() >= 0) {
                    // Several pages after the same slide keep the order they were given in.
                    int earlier = placedAfter.merge(page.after(), 1, Integer::sum) - 1;
                    pptx.setSlideOrder(copy, pptx.getSlides().indexOf(originals.get(page.after())) + 1 + earlier);
                }
            }
            try (OutputStream os = Files.newOutputStream(file)) { pptx.write(os); }
        }
    }

    /**
     * {title shape, largest other text shape} of a slide, or null. Title detection mirrors patchPptx;
     * without a named title (generated decks name shapes "Text 0", "Text 1") the first text shape is the title.
     */
    private static XSLFTextShape[] titleAndBody(XSLFSlide slide) {
        XSLFTextShape title = null;
        List<XSLFTextShape> texts = new java.util.ArrayList<>();
        for (XSLFShape shape : slide.getShapes()) {
            if (!(shape instanceof XSLFAutoShape ts) || ts.getText().isBlank()) continue;
            String name = ts.getShapeName() == null ? "" : ts.getShapeName().toLowerCase(java.util.Locale.ROOT);
            if (name.contains("title") || name.equals("1")) title = ts;
            else texts.add(ts);
        }
        if (title == null && !texts.isEmpty()) title = texts.removeFirst();
        XSLFTextShape body = texts.stream().max(java.util.Comparator.comparingDouble(DirectPatchService::area)).orElse(null);
        return title == null || body == null ? null : new XSLFTextShape[]{title, body};
    }

    private static double area(XSLFShape shape) {
        return shape.getAnchor().getWidth() * shape.getAnchor().getHeight();
    }

    /** One paragraph per line, each a copy of the shape's first paragraph (bullet, indent, font kept). */
    private static void fillLines(XSLFTextShape shape, List<String> lines) {
        var body = ((org.openxmlformats.schemas.presentationml.x2006.main.CTShape) shape.getXmlObject()).getTxBody();
        var proto = (org.openxmlformats.schemas.drawingml.x2006.main.CTTextParagraph) body.getPArray(0).copy();
        while (proto.sizeOfFldArray() > 0) proto.removeFld(0);
        while (proto.sizeOfBrArray() > 0) proto.removeBr(0);
        while (proto.sizeOfRArray() > 1) proto.removeR(1);
        if (proto.sizeOfRArray() == 0) proto.addNewR();
        while (body.sizeOfPArray() > 0) body.removeP(0);
        for (String line : lines) {
            var p = body.addNewP();
            p.set(proto);
            p.getRArray(0).setT(line);
        }
    }

    private void addDocxSections(Path file, List<NewPage> pages) throws IOException {
        XWPFDocument doc;
        try (var in = Files.newInputStream(file)) { doc = new XWPFDocument(in); }
        try (doc) {
            XWPFParagraph heading = null, item = null, plain = null;
            for (XWPFParagraph p : doc.getParagraphs()) {
                if (p.getText().isBlank()) continue;
                String style = p.getStyleID() == null ? "" : p.getStyleID().toLowerCase(java.util.Locale.ROOT);
                // Turkish Word names heading styles "Balk1", "Balk2"...
                if (heading == null && (style.startsWith("heading") || style.startsWith("balk"))) heading = p;
                else if (item == null && p.getNumID() != null) item = p;
                else if (plain == null && (style.isEmpty() || style.equals("normal"))) plain = p;
            }
            if (heading == null) throw new IllegalArgumentException("Örnek alınacak başlık paragrafı bulunamadı.");
            if (item == null) item = plain != null ? plain : heading;
            // Block k counts non-empty paragraphs and tables, as in patchDocx and the preview.
            var bodyElements = doc.getBodyElements();
            List<Integer> blockAt = new java.util.ArrayList<>();
            for (int i = 0; i < bodyElements.size(); i++)
                if (bodyElements.get(i) instanceof XWPFTable || bodyElements.get(i) instanceof XWPFParagraph p && !p.getText().isBlank()) blockAt.add(i);
            // Taken before inserting: the body element list shifts with every new paragraph.
            List<org.apache.xmlbeans.XmlObject> nextAfter = blockAt.stream().map(i -> i + 1 < bodyElements.size() ? xml(bodyElements.get(i + 1)) : null).toList();
            var sectPr = doc.getDocument().getBody().isSetSectPr() ? doc.getDocument().getBody().getSectPr() : null;
            for (NewPage page : pages) {
                if (page.after() >= blockAt.size()) throw new IllegalArgumentException("Böyle bir paragraf yok: " + page.after());
                boolean atEnd = page.after() < 0 || page.after() == blockAt.size() - 1;
                var anchor = atEnd ? sectPr : nextAfter.get(page.after());
                if (!atEnd && anchor == null) throw new IllegalArgumentException("Bu paragraftan sonra sayfa eklenemiyor.");
                var lines = new java.util.ArrayList<org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP>();
                // Right after the title the new page shares the title page; elsewhere it starts a page.
                if (page.after() != 0) lines.add(pageBreak());
                lines.add(copyStyle(heading, page.title()));
                for (String bullet : page.bullets()) lines.add(copyStyle(item, bullet));
                if (!atEnd) lines.add(pageBreak());
                for (var ctp : lines) {
                    XWPFParagraph added = anchor == null ? doc.createParagraph() : doc.insertNewParagraph(anchor.newCursor());
                    added.getCTP().set(ctp);
                }
            }
            try (OutputStream os = Files.newOutputStream(file)) { doc.write(os); }
        }
    }

    private static org.apache.xmlbeans.XmlObject xml(IBodyElement element) {
        return element instanceof XWPFParagraph p ? p.getCTP() : element instanceof XWPFTable t ? t.getCTTbl() : null;
    }

    private static org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP copyStyle(XWPFParagraph model, String text) {
        var ctp = org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP.Factory.newInstance();
        if (model.getCTP().isSetPPr()) {
            var ppr = (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr) model.getCTP().getPPr().copy();
            if (ppr.isSetSectPr()) ppr.unsetSectPr();
            if (ppr.isSetPageBreakBefore()) ppr.unsetPageBreakBefore();
            ctp.setPPr(ppr);
        }
        var run = ctp.addNewR();
        model.getRuns().stream().filter(r -> r.getCTR().isSetRPr()).findFirst()
                .ifPresent(r -> run.setRPr((org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr) r.getCTR().getRPr().copy()));
        run.addNewT().setStringValue(text);
        return ctp;
    }

    private static org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP pageBreak() {
        var ctp = org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP.Factory.newInstance();
        ctp.addNewR().addNewBr().setType(org.openxmlformats.schemas.wordprocessingml.x2006.main.STBrType.PAGE);
        return ctp;
    }
}
