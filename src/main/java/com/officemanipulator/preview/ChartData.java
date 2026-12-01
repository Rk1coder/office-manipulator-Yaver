package com.officemanipulator.preview;

import org.apache.poi.xddf.usermodel.chart.XDDFChart;
import org.apache.poi.xddf.usermodel.chart.XDDFChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A chart's data as text slots — {categories: [..], series: [{title, values: [..]}]} — so a template
 * edit can rewrite a chart for a new topic like any other text. Writing replaces the cached values the
 * chart is drawn from and, when it can be opened, the embedded workbook behind "Edit data". The workbook
 * is never loaded through the chart: POI rewrites it on save and fails on some real files (e.g. a table
 * range "A1:B5'"), which would lose the whole presentation.
 */
public final class ChartData {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChartData.class);
    private static final String C = "http://schemas.openxmlformats.org/drawingml/2006/chart";
    private static final String EMBEDDED_PACKAGE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/package";

    private ChartData() {}

    /** Null when the chart is a kind POI cannot read (the slide keeps it untouched). */
    public static Map<String, Object> read(XDDFChart chart) {
        try {
            singleLevelCategories(chart);
            List<String> categories = null;
            List<Map<String, Object>> series = new ArrayList<>();
            for (XDDFChartData data : chart.getChartSeries())
                for (int i = 0; i < data.getSeriesCount(); i++) {
                    var s = data.getSeries(i);
                    if (categories == null) {
                        categories = new ArrayList<>();
                        for (int p = 0; p < s.getCategoryData().getPointCount(); p++) categories.add(String.valueOf(s.getCategoryData().getPointAt(p)));
                    }
                    List<String> values = new ArrayList<>();
                    for (int p = 0; p < s.getValuesData().getPointCount(); p++) values.add(format(s.getValuesData().getPointAt(p)));
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("title", title(s));
                    one.put("values", values);
                    series.add(one);
                }
            if (categories == null) return null;
            Map<String, Object> slots = new LinkedHashMap<>();
            slots.put("categories", categories);
            slots.put("series", series);
            return slots;
        } catch (RuntimeException e) {
            log.info("Chart data not readable, the chart is kept as it is: {}", e.toString());
            return null;
        }
    }

    /** Writes {@code slots} (the shape {@link #read} returns) into the chart. */
    @SuppressWarnings("unchecked")
    public static void write(XDDFChart chart, Map<String, Object> slots) {
        singleLevelCategories(chart);
        String[] categories = ((List<String>) slots.get("categories")).toArray(String[]::new);
        var series = (List<Map<String, Object>>) slots.get("series");
        var cells = new LinkedHashMap<String, Object>(); // workbook cell ("Sheet1!$B$2") → new value
        int k = 0;
        for (XDDFChartData data : chart.getChartSeries())
            for (int i = 0; i < data.getSeriesCount(); i++) {
                var s = data.getSeries(i);
                var next = series.get(k++);
                Double[] values = ((List<String>) next.get("values")).stream().map(ChartData::number).toArray(Double[]::new);
                String oldCategoryRef = s.getCategoryData().getDataRangeReference(), oldValueRef = s.getValuesData().getDataRangeReference();
                String categoryRef = resize(oldCategoryRef, categories.length), valueRef = resize(oldValueRef, values.length);
                // Cells the shorter data no longer covers are cleared, so "Edit data" shows no stale rows.
                cells(oldCategoryRef, new Object[0], cells);
                cells(oldValueRef, new Object[0], cells);
                s.replaceData(XDDFDataSourcesFactory.fromArray(categories, categoryRef), XDDFDataSourcesFactory.fromArray(values, valueRef));
                s.plot(); // the series' cached points only; XDDFChart.plot would load (and later re-save) the workbook
                String title = String.valueOf(next.get("title"));
                if (!title.equals(title(s))) setTitle(s, title, cells);
                cells(categoryRef, categories, cells);
                cells(valueRef, values, cells);
            }
        updateWorkbook(chart, cells);
    }

    /** pptxgenjs writes plain category labels as a one-level "multi-level" list, which POI reads as no
     * categories; that list becomes the equivalent plain one. */
    private static void singleLevelCategories(XDDFChart chart) {
        for (var object : chart.getCTChartSpace().selectPath(
                "declare namespace c='http://schemas.openxmlformats.org/drawingml/2006/chart' .//c:cat")) {
            if (!(object instanceof org.openxmlformats.schemas.drawingml.x2006.chart.CTAxDataSource cat)) continue;
            // ooxml-lite has no class for multiLvlStrRef: any typed access fails, so it is walked as plain XML.
            try (var multi = cat.newCursor()) {
                if (!multi.toChild(C, "multiLvlStrRef")) continue;
                String formula = "";
                List<String[]> points = new ArrayList<>();
                int levels = 0;
                try (var c = multi.newCursor()) {
                    if (c.toChild(C, "f")) formula = c.getTextValue();
                }
                try (var c = multi.newCursor()) {
                    if (c.toChild(C, "multiLvlStrCache") && c.toChild(C, "lvl")) {
                        levels = 1;
                        try (var more = c.newCursor()) { if (more.toNextSibling(C, "lvl")) levels = 2; }
                        if (c.toChild(C, "pt")) do {
                            String idx = c.getAttributeText(new javax.xml.namespace.QName("idx"));
                            try (var v = c.newCursor()) { points.add(new String[]{idx, v.toChild(C, "v") ? v.getTextValue() : ""}); }
                        } while (c.toNextSibling(C, "pt"));
                    }
                }
                if (levels != 1) continue;
                var plain = org.openxmlformats.schemas.drawingml.x2006.chart.CTStrRef.Factory.newInstance();
                plain.setF(formula);
                var cache = plain.addNewStrCache();
                long count = 0;
                for (String[] pt : points) {
                    var copy = cache.addNewPt();
                    copy.setIdx(Long.parseLong(pt[0]));
                    copy.setV(pt[1]);
                    count = Math.max(count, Long.parseLong(pt[0]) + 1);
                }
                cache.addNewPtCount().setVal(count);
                multi.removeXml();
                cat.setStrRef(plain);
            }
        }
    }

    private static org.openxmlformats.schemas.drawingml.x2006.chart.CTSerTx seriesText(XDDFChartData.Series series) {
        try {
            // shortcut: the series text has no public getter in POI 5.3; read it from the series XML.
            var method = XDDFChartData.Series.class.getDeclaredMethod("getSeriesText");
            method.setAccessible(true);
            return (org.openxmlformats.schemas.drawingml.x2006.chart.CTSerTx) method.invoke(series);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static String title(XDDFChartData.Series series) {
        var text = seriesText(series);
        if (text == null) return "";
        if (text.isSetV()) return text.getV();
        if (text.isSetStrRef() && text.getStrRef().isSetStrCache() && text.getStrRef().getStrCache().sizeOfPtArray() > 0)
            return text.getStrRef().getStrCache().getPtArray(0).getV();
        return "";
    }

    /** Keeps the title's link to its workbook cell (XDDF's setTitle would add a second, invalid value next to it). */
    private static void setTitle(XDDFChartData.Series series, String title, Map<String, Object> cells) {
        var text = seriesText(series);
        if (text != null && text.isSetStrRef()) {
            var ref = text.getStrRef();
            var cache = ref.isSetStrCache() ? ref.getStrCache() : ref.addNewStrCache();
            while (cache.sizeOfPtArray() > 0) cache.removePt(0);
            var pt = cache.addNewPt();
            pt.setIdx(0);
            pt.setV(title);
            if (!cache.isSetPtCount()) cache.addNewPtCount();
            cache.getPtCount().setVal(1);
            cells(ref.getF(), new Object[]{title}, cells);
        } else series.setTitle(title);
    }

    private static String format(Number value) {
        if (value == null) return "";
        return new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
    }

    /** "1.250", "1,250.5", "%30", "12,5" → a number; blank → no point. */
    public static Double number(String text) {
        String digits = text.replaceAll("[^0-9,.\\-]", "");
        if (digits.isEmpty()) return null;
        int comma = digits.lastIndexOf(','), dot = digits.lastIndexOf('.');
        int decimal = Math.max(comma, dot); // with both kinds, the last one is the decimal separator
        if (decimal >= 0 && (comma < 0 || dot < 0)) {
            char sep = digits.charAt(decimal);
            String before = digits.substring(0, decimal);
            // One kind only: repeated ("1.250.000") or a single one before exactly three digits ("1.250", not "0.125") is thousands.
            boolean thousands = before.indexOf(sep) >= 0
                    || digits.length() - decimal - 1 == 3 && !before.replace("-", "").matches("0*");
            if (thousands) decimal = -1;
        }
        String whole = (decimal < 0 ? digits : digits.substring(0, decimal)).replaceAll("[,.]", "");
        String fraction = decimal < 0 ? "" : digits.substring(decimal + 1).replaceAll("[,.]", "");
        try {
            return Double.valueOf(whole + (fraction.isEmpty() ? "" : "." + fraction));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Grafik değeri sayı değil: " + text);
        }
    }

    /** The same range starting at the same cell, grown or shrunk to {@code n} cells along its direction. */
    public static String resize(String range, int n) {
        if (range == null || range.isBlank() || n < 1) return range;
        try {
            var area = new org.apache.poi.ss.util.AreaReference(range, org.apache.poi.ss.SpreadsheetVersion.EXCEL2007);
            var first = area.getFirstCell();
            boolean across = area.getFirstCell().getRow() == area.getLastCell().getRow() && area.getFirstCell().getCol() != area.getLastCell().getCol();
            var last = new org.apache.poi.ss.util.CellReference(first.getSheetName(), first.getRow() + (across ? 0 : n - 1),
                    first.getCol() + (across ? n - 1 : 0), true, true);
            return new org.apache.poi.ss.util.AreaReference(first, last, org.apache.poi.ss.SpreadsheetVersion.EXCEL2007).formatAsString();
        } catch (RuntimeException e) {
            return range;
        }
    }

    private static void cells(String range, Object[] values, Map<String, Object> cells) {
        if (range == null || range.isBlank()) return;
        try {
            var area = new org.apache.poi.ss.util.AreaReference(range, org.apache.poi.ss.SpreadsheetVersion.EXCEL2007);
            var refs = area.getAllReferencedCells();
            for (int i = 0; i < refs.length; i++) cells.put(refs[i].formatAsString(), i < values.length ? values[i] : null);
        } catch (RuntimeException e) {
            log.info("Chart range {} not understood, its workbook cells are left: {}", range, e.toString());
        }
    }

    /** Opens the embedded workbook on its own; a workbook POI cannot write back stays as it was. */
    private static void updateWorkbook(XDDFChart chart, Map<String, Object> cells) {
        if (cells.isEmpty()) return;
        try {
            var relations = chart.getPackagePart().getRelationshipsByType(EMBEDDED_PACKAGE);
            if (relations.size() == 0) return;
            var part = chart.getPackagePart().getRelatedPart(relations.getRelationship(0));
            byte[] updated;
            try (var in = part.getInputStream(); var pkg = org.apache.poi.openxml4j.opc.OPCPackage.open(in)) {
                // pptxgenjs writes table ranges like "A1:B5'", which POI refuses; the stray quote is dropped.
                for (var table : pkg.getPartsByContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.table+xml")) {
                    String xml;
                    try (var tin = table.getInputStream()) { xml = new String(tin.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
                    String fixed = xml.replaceAll("ref=\"([A-Z0-9:$]+)'\"", "ref=\"$1\"");
                    if (!fixed.equals(xml)) try (var tout = table.getOutputStream()) { tout.write(fixed.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
                }
                var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(pkg);
                cells.forEach((ref, value) -> {
                    var cell = new org.apache.poi.ss.util.CellReference(ref);
                    var sheet = cell.getSheetName() == null ? wb.getSheetAt(0) : wb.getSheet(cell.getSheetName());
                    if (sheet == null) return;
                    var row = sheet.getRow(cell.getRow()) == null ? sheet.createRow(cell.getRow()) : sheet.getRow(cell.getRow());
                    var c = row.getCell(cell.getCol()) == null ? row.createCell(cell.getCol()) : row.getCell(cell.getCol());
                    if (value instanceof Double d) c.setCellValue(d);
                    else if (value == null) c.setBlank();
                    else c.setCellValue(String.valueOf(value));
                });
                var out = new java.io.ByteArrayOutputStream();
                wb.write(out);
                updated = out.toByteArray();
            }
            try (var os = part.getOutputStream()) { os.write(updated); }
        } catch (Exception e) {
            log.info("Embedded chart workbook left as it was (the chart shows the new values): {}", e.toString());
        }
    }
}
