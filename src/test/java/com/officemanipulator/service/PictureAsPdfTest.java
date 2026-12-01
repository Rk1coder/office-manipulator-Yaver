package com.officemanipulator.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PictureAsPdfTest {
    @Test void aPictureBecomesOnePageAt150DpiAndGarbageIsRefused() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(300, 150, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
        try (var pdf = org.apache.pdfbox.Loader.loadPDF(JobService.pictureAsPdf(png.toByteArray()))) {
            assertEquals(1, pdf.getNumberOfPages());
            assertEquals(144f, pdf.getPage(0).getMediaBox().getWidth());
            assertEquals(72f, pdf.getPage(0).getMediaBox().getHeight());
        }
        assertThrows(IllegalArgumentException.class, () -> JobService.pictureAsPdf(new byte[]{1, 2, 3}));
    }
}
