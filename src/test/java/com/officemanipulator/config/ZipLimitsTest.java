package com.officemanipulator.config;

import com.officemanipulator.domain.OutputFormat;
import com.officemanipulator.office.OfficeDocumentClient;
import com.officemanipulator.validator.FileValidator;
import org.apache.poi.sl.usermodel.PictureData.PictureType;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class ZipLimitsTest {
    @TempDir Path dir;

    /** A real customer deck was refused because its EMF drawing compressed a little better than 100:1. */
    @Test void aPresentationWithAVeryCompressibleDrawingIsAccepted() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var deck = new XMLSlideShow()) {
            byte[] emf = new byte[900_000];
            for (int i = 0; i < emf.length; i += 600) emf[i] = (byte) i; // compresses far better than 100:1
            deck.createSlide().createPicture(deck.addPicture(emf, PictureType.EMF));
            deck.write(bytes);
        }
        Path file = Files.write(dir.resolve("emf.pptx"), bytes.toByteArray());
        ZipLimits.apply();

        assertDoesNotThrow(() -> OfficeDocumentClient.validate(bytes.toByteArray(), OutputFormat.PPTX));
        assertDoesNotThrow(() -> new FileValidator().validate(file, OutputFormat.PPTX));
    }
}
