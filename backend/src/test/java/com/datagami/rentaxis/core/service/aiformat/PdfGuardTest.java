package com.datagami.rentaxis.core.service.aiformat;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.zip.Deflater;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * {@link PdfGuard#preScan} against hand-built PDFs that try to hide a decode bomb from
 * it, or to make the scan itself expensive (PR #525 review, round 2). Each stream here
 * is enough to break the per-stream limit, so a refusal means the scan measured it.
 */
class PdfGuardTest {

    /** 17 MB of zeros, deflated (zlib, as PDFBox reads it): past the 16 MB per-stream limit. */
    private static final byte[] BOMB = deflate(new byte[17 * 1024 * 1024]);

    private static byte[] deflate(byte[] raw) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    /** Concatenates Latin-1 text and raw bytes into one file. */
    private static byte[] pdf(Object... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("%PDF-1.7\n".getBytes(StandardCharsets.ISO_8859_1));
        for (Object p : parts) {
            out.writeBytes(p instanceof byte[] b ? b : p.toString().getBytes(StandardCharsets.ISO_8859_1));
        }
        return out.toByteArray();
    }

    /** One object: {@code dict}, then the stream keyword, a line break and {@code data}. */
    private static Object[] streamObject(String dict, byte[] data) {
        return new Object[]{"1 0 obj\n" + dict + "\nstream\n", data, "\nendstream\nendobj\n"};
    }

    private static void refused(byte[] pdf, String message) {
        assertThatThrownBy(() -> PdfGuard.preScan(pdf))
                .isInstanceOf(AiFormatException.class)
                .satisfies(e -> assertThat(((AiFormatException) e).reason()).isEqualTo(AiFormatException.Reason.BAD_FILE))
                .hasMessage(message);
    }

    private static String repeat(String s, int n) {
        return s.repeat(n);
    }

    // ------------------------------------------------------------------ the scan's own cost

    @Test
    void thousandsOfStreamKeywordsWithNoObjAreScannedInLinearTime() {
        // ~5 MB: 19,000 keywords, each followed by padding, and no "obj" anywhere. A backward
        // search for "obj" from every keyword reads back to the start each time (O(n^2)).
        StringBuilder sb = new StringBuilder();
        String pad = "x".repeat(250) + "\n";
        for (int i = 0; i < 19_000; i++) sb.append("stream\n").append(pad);
        byte[] pdf = pdf(sb);
        assertThat(pdf.length).isGreaterThan(4_500_000);
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> PdfGuard.preScan(pdf));
    }

    @Test
    void moreStreamKeywordsThanTheCapAreRefused() {
        byte[] tooMany = pdf(repeat("stream\nendstream\n", PdfGuard.MAX_STREAMS + 1));
        refused(tooMany, PdfGuard.TOO_COMPLEX);
        // The ~290k keywords a 5 MB file can hold: refused, and fast.
        byte[] full = pdf(repeat("stream\nendstream\n", 290_000));
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> refused(full, PdfGuard.TOO_COMPLEX));
    }

    @Test
    void streamKeywordsUpToTheCapAreScanned() {
        byte[] atCap = pdf(repeat("stream\nendstream\n", PdfGuard.MAX_STREAMS));
        assertThatCode(() -> PdfGuard.preScan(atCap)).doesNotThrowAnyException();
    }

    @Test
    void moreDistinctFilterChainsThanTheCapAreRefused() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= PdfGuard.MAX_FILTER_CHAINS + 1; i++) {
            sb.append("<< /Filter [").append(" /FlateDecode".repeat(i)).append(" ] >>\n");
        }
        refused(pdf(sb), PdfGuard.TOO_COMPLEX);
    }

    @Test
    void rawBytesReadByAllDecodesTogetherAreCapped() {
        // Hex decoding skips white space and reads on to '>' or the end of the file: every one
        // of 100 streams reads the 4 MB of spaces after it (400 MB) and decodes almost nothing.
        byte[] pdf = pdf("<< /Filter /AHx >>\n", repeat("stream\n", 100), " ".repeat(4 * 1024 * 1024));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> refused(pdf, PdfGuard.TOO_MUCH_DATA));
    }

    @Test
    void anIntermediateStageTheNextFilterRejectsStillCountsAsDecodedData() {
        // Stage one inflates 15 MB of 'x' (under the per-stream limit); stage two rejects it
        // at once. Five such streams are 75 MB of work: past the 64 MB whole-file limit.
        byte[] stage = deflate("x".repeat(15 * 1024 * 1024).getBytes(StandardCharsets.ISO_8859_1));
        Object[] parts = new Object[5 * 3];
        for (int s = 0; s < 5; s++) {
            Object[] obj = streamObject("<< /Filter [/FlateDecode /FlateDecode] /Length " + stage.length + " >>", stage);
            System.arraycopy(obj, 0, parts, s * 3, 3);
        }
        refused(pdf(parts), PdfGuard.TOO_MUCH_DATA);
    }

    // ------------------------------------------------------------------ which dictionary a stream has

    @Test
    void aFilterBeforeTheWordObjInAStringIsStillMeasured() {
        refused(pdf(streamObject("<< /Filter /FlateDecode /X (obj) /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aFilterBeforeANestedDictionaryIsStillMeasured() {
        refused(pdf(streamObject("<< /Filter /FlateDecode /DecodeParms << /Columns 1 >> /Length "
                + BOMB.length + " >>", BOMB)), PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aFilterPaddedFarFromItsStreamKeywordIsStillMeasured() {
        String pad = "(" + "x".repeat(20_000) + ")";
        refused(pdf(streamObject("<< /Filter /FlateDecode /Pad " + pad + " /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aStreamCallingItselfAnImageIsStillMeasured() {
        // A page's /Contents is decoded during text extraction whatever its dictionary claims.
        refused(pdf(streamObject("<< /Subtype /Image /Filter /FlateDecode /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void anImageCodecStreamIsNotDecoded() {
        byte[] noise = new byte[64 * 1024];
        new java.util.Random(7).nextBytes(noise);
        assertThatCode(() -> PdfGuard.preScan(pdf(streamObject("<< /Subtype /Image /Filter /DCTDecode >>", noise))))
                .doesNotThrowAnyException();
    }

    @Test
    void filterSpellingsPdfBoxAcceptsAreMeasured() {
        // #xx escapes in the key and the value
        refused(pdf(streamObject("<< /Filt#65r /Fl#61teDecode /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.TOO_MUCH_DATA);
        // a comment between the key and its value, and inside an array
        refused(pdf(streamObject("<< /Filter %]\n[ %]\n /FlateDecode ] /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aFilterArrayHoldingAReferenceIsRefused() {
        refused(pdf(streamObject("<< /Filter [ 7 0 R ] /Length " + BOMB.length + " >>", BOMB)),
                PdfGuard.UNSUPPORTED_COMPRESSION);
    }

    @Test
    void aFilterValueThatCannotBeReadIsRefusedNotSkipped() {
        refused(pdf(streamObject("<< /Filter [ /FlateDecode" + " ".repeat(5000) + "] >>", BOMB)),
                PdfGuard.UNSUPPORTED_COMPRESSION);
    }

    // ------------------------------------------------------------------ where a stream's data ends

    @Test
    void compressedDataHoldingTheBytesEndstreamIsMeasuredToItsOwnEnd() {
        // A stored block puts "endstream" in the raw data; the zeros follow it, compressed.
        Deflater d = new Deflater(Deflater.NO_COMPRESSION);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        d.setInput("endstream".getBytes(StandardCharsets.ISO_8859_1));
        int n;
        while ((n = d.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH)) > 0) out.write(buf, 0, n);
        d.setLevel(Deflater.BEST_COMPRESSION);
        d.setInput(new byte[17 * 1024 * 1024]);
        d.finish();
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        byte[] data = out.toByteArray();
        String raw = new String(data, StandardCharsets.ISO_8859_1);
        assertThat(raw.indexOf("endstream")).isBetween(0, 64);

        refused(pdf(streamObject("<< /Filter /FlateDecode /Length " + data.length + " >>", data)),
                PdfGuard.TOO_MUCH_DATA);
    }

    // ------------------------------------------------------------------ a keyword with no line break

    /** A one-page PDF saved by PDFBox, with every "stream\r\n" turned into "stream  " (offsets unchanged). */
    private static byte[] withoutLineBreakAfterStream(byte[] saved) {
        String latin = new String(saved, StandardCharsets.ISO_8859_1);
        assertThat(latin).contains("stream\r\n");
        return latin.replace("stream\r\n", "stream  ").getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void pdfBoxReadsAStreamWhoseKeywordHasNoLineBreak() throws IOException {
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.COURIER), 10);
                cs.newLineAtOffset(50, 700);
                cs.showText("Unit G01 rent 60000");
                cs.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            saved = out.toByteArray();
        }
        byte[] patched = withoutLineBreakAfterStream(saved);
        assertThat(new String(patched, StandardCharsets.ISO_8859_1)).doesNotContain("stream\r\n");
        try (PDDocument doc = Loader.loadPDF(patched)) {
            assertThat(new PDFTextStripper().getText(doc)).contains("Unit G01 rent 60000");
        }
    }

    @Test
    void aBombWhoseStreamKeywordHasNoLineBreakIsMeasured() throws IOException {
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            byte[] spaces = new byte[64 * 1024 * 1024];
            Arrays.fill(spaces, (byte) ' ');
            page.setContents(new PDStream(doc, new ByteArrayInputStream(spaces), COSName.FLATE_DECODE));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            saved = out.toByteArray();
        }
        refused(withoutLineBreakAfterStream(saved), PdfGuard.TOO_MUCH_DATA);
    }

    // ------------------------------------------------------------------ sizes a file declares (round 3)

    /** A one-object PDF whose stream is {@code data} under {@code dict}: no bomb in the data, only in what it declares. */
    private static byte[] declaring(String dict, byte[] data) {
        return pdf(streamObject(dict, data));
    }

    private static final byte[] TINY = {0x00, 0x01, 0x02};

    @Test
    void ccittWithAHugeDeclaredBitmapIsRefused() {
        // (60000+7)/8 x 60000 = 450 MB, from three bytes of data.
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /K -1 /Columns 60000 /Rows 60000 >> /Length 3 >>",
                TINY), PdfGuard.TOO_MUCH_DATA);
        // The abbreviation, and the parameters in an array beside the filter's.
        refused(declaring("<< /Filter [/FlateDecode /CCF] /DecodeParms [null << /Columns 4096 /Rows 999999 >>] >>",
                TINY), PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void ccittRowsTakenFromTheStreamsHeightAreCounted() {
        // No /Rows: PDFBox takes the stream's /Height (or /H).
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /Columns 1728 >> /Height 2000000 >>", TINY),
                PdfGuard.TOO_MUCH_DATA);
        refused(declaring("<< /Filter /CCITTFaxDecode /H 2000000 >>", TINY), PdfGuard.TOO_MUCH_DATA);
        // A real height is read as its integer part by PDFBox, so it counts too.
        refused(declaring("<< /Filter /CCITTFaxDecode /Height 2000000.5 >>", TINY), PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void ccittColumnsAloneArePastTheirOwnLimit() {
        // No rows at all: the bitmap is empty, but two int arrays of Columns entries are not.
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /Columns 1000000000 >> >>", TINY),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void ccittSizesThatAreNotDirectIntegersAreRefused() {
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /Columns 9 0 R /Rows 10 >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /Columns 100 /Rows 12.5 >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /Columns -8 /Rows -1000000 >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter /CCITTFaxDecode /Height 4 0 R >>", TINY), PdfGuard.TOO_COMPLEX);
    }

    @Test
    void aFaxPageOfOrdinarySizeIsMeasuredAndAllowed() {
        // A4 at 200 dpi: 1728 x 2339, 505 KB of bitmap. Rows absent and Height 0 are bounded too.
        assertThatCode(() -> PdfGuard.preScan(declaring(
                "<< /Subtype /Image /Width 1728 /Height 2339 /Filter /CCITTFaxDecode"
                        + " /DecodeParms << /K -1 /Columns 1728 /Rows 2339 /BlackIs1 true >> >>", TINY)))
                .doesNotThrowAnyException();
        assertThatCode(() -> PdfGuard.preScan(declaring("<< /Filter /CCITTFaxDecode /DecodeParms << /K -1 >> >>", TINY)))
                .doesNotThrowAnyException();
    }

    @Test
    void aDecodeParmsByReferenceIsRefusedItsValuesCouldBeOutOfSight() {
        // 7 0 R could be in a compressed object stream, where the scan cannot read /Columns.
        refused(declaring("<< /Filter /FlateDecode /DecodeParms 7 0 R >>", TINY), PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter [/AHx /Fl] /DP [null 7 0 R] >>", TINY), PdfGuard.TOO_COMPLEX);
        // A reference inside a parameter dictionary (JBIG2's globals) is not one of the sizes.
        assertThatCode(() -> PdfGuard.preScan(declaring(
                "<< /Filter [/JBIG2Decode] /DecodeParms [<< /JBIG2Globals 12 0 R >>] >>", TINY)))
                .doesNotThrowAnyException();
    }

    @Test
    void aPredictorRowSizedFromAHugeColumnsIsRefused() {
        // PDFBox allocates two rows of Columns x Colors x BitsPerComponent / 8 bytes: 2 x 2 GB here.
        refused(declaring("<< /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 2000000000 >> >>", TINY),
                PdfGuard.TOO_MUCH_DATA);
        refused(declaring("<< /Filter /LZWDecode /DecodeParms << /Predictor 2 /Columns 4096 /Colors 32"
                + " /BitsPerComponent 1000 >> >>", TINY), PdfGuard.TOO_MUCH_DATA);
        // The predictor in one dictionary, the columns in another: both still count.
        refused(pdf("<< /DecodeParms << /Predictor 15 >> >>\n<< /DecodeParms << /Columns 99999999 >> >>\n"),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void predictorSizesThatAreNotDirectIntegersAreRefused() {
        refused(declaring("<< /Filter /FlateDecode /DecodeParms << /Predictor 5 0 R /Columns 4 >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 5 0 R >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
        refused(declaring("<< /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 4 /Colors 3 0 R >> >>", TINY),
                PdfGuard.TOO_COMPLEX);
    }

    @Test
    void aCompressedPdfAndAnOrdinaryXrefStreamPredictorAreAllowed() throws IOException {
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            for (int p = 0; p < 3; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                    cs.newLineAtOffset(50, 700);
                    cs.showText("Unit G0" + p + " rent 60000");
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out, CompressParameters.DEFAULT_COMPRESSION);
            saved = out.toByteArray();
        }
        assertThat(new String(saved, StandardCharsets.ISO_8859_1)).contains("/ObjStm").contains("/XRef");
        assertThatCode(() -> PdfGuard.preScan(saved)).doesNotThrowAnyException();
        // PDFBox writes its xref stream without a predictor; other writers use PNG Up on 5-byte rows.
        assertThatCode(() -> PdfGuard.preScan(declaring(
                "<< /Type /XRef /W [1 3 1] /Filter /FlateDecode /DecodeParms << /Columns 5 /Predictor 12 >> >>",
                deflate(new byte[600])))).doesNotThrowAnyException();
    }

    @Test
    void keysInsideALongCommentDoNotMakeTheValueScanQuadratic() {
        // Lines of "/H %" keys, each line a comment followed by a number: every key's value read
        // steps over the rest of its line (under the 1 KB a value may be looked for), so the
        // reads together are quadratic in the line length; 4 MB of them is ~500M characters.
        byte[] pdf = pdf(("%" + "/H %".repeat(240) + "\n5\n").repeat(4200));
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> refused(pdf, PdfGuard.TOO_COMPLEX));
    }

    // ------------------------------------------------------------------ JPEG frame headers

    /** A real baseline JPEG of {@code w x h}, written by the JDK. */
    private static byte[] jpeg(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(0x1B1B1B));
        g.fillRect(0, 0, w, h);
        g.setColor(new Color(0xEEC046));
        g.fillOval(w / 4, h / 4, w / 2, h / 2);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(img, "jpg", out)).isTrue();
        return out.toByteArray();
    }

    /** {@code jpeg} with its frame header (SOF0) claiming {@code w x h}. */
    private static byte[] claiming(byte[] jpeg, int w, int h) {
        byte[] out = jpeg.clone();
        for (int i = 2; i + 8 < out.length; i++) {
            if ((out[i] & 0xFF) == 0xFF && (out[i + 1] & 0xFF) == 0xC0) {
                out[i + 5] = (byte) (h >> 8);
                out[i + 6] = (byte) h;
                out[i + 7] = (byte) (w >> 8);
                out[i + 8] = (byte) w;
                return out;
            }
        }
        throw new AssertionError("no SOF0");
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    @Test
    void aJpegWhoseFrameClaimsAHugeRasterIsRefused() throws IOException {
        // 20000 x 20000 x 3 = 1.2 GB of raster, which the JDK's reader allocates before reading any data.
        byte[] bomb = claiming(jpeg(64, 32), 20000, 20000);
        refused(declaring("<< /Filter /DCTDecode /Length " + bomb.length + " >>", bomb), PdfGuard.TOO_MUCH_DATA);
        // As a page's contents, which the text extraction does decode.
        refused(declaring("<< /Filter /DCT >>", bomb), PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aJpegFrameIsFoundPastGarbageAndAfterATablesOnlyImage() throws IOException {
        byte[] bomb = claiming(jpeg(64, 32), 20000, 20000);
        // DCTDecode skips one LF; libjpeg skips bytes that are not a marker between segments.
        byte[] garbage = concat(new byte[]{0x0A, (byte) 0xFF, (byte) 0xD8}, "junk".getBytes(StandardCharsets.ISO_8859_1),
                Arrays.copyOfRange(bomb, 2, bomb.length));
        refused(declaring("<< /Filter /DCTDecode >>", garbage), PdfGuard.TOO_MUCH_DATA);
        // SOI, a table, EOI: the reader treats that as tables only and reads the next image.
        byte[] tablesOnly = HexFormat.of().parseHex("FFD8FFFE0004414BFFD9");
        refused(declaring("<< /Filter /DCTDecode >>", concat(tablesOnly, "pad".getBytes(StandardCharsets.ISO_8859_1), bomb)),
                PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aJpegBehindAnotherFilterIsCheckedAsItDecodes() throws IOException {
        byte[] bomb = claiming(jpeg(64, 32), 20000, 20000);
        byte[] hex = (HexFormat.of().formatHex(bomb) + ">").getBytes(StandardCharsets.ISO_8859_1);
        refused(declaring("<< /Filter [/ASCIIHexDecode /DCTDecode] >>", hex), PdfGuard.TOO_MUCH_DATA);
        refused(declaring("<< /Filter [/FlateDecode /DCTDecode] >>", deflate(bomb)), PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aPdfWithAJpegLogoStillReads() throws IOException {
        byte[] logo = jpeg(600, 200);
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject image = JPEGFactory.createFromByteArray(doc, logo);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(image, 50, 650, 150, 50);
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                cs.newLineAtOffset(50, 600);
                cs.showText("Unit    Rent");
                cs.newLineAtOffset(0, -14);
                cs.showText("G01    60000");
                cs.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            saved = out.toByteArray();
        }
        assertThat(new String(saved, StandardCharsets.ISO_8859_1)).contains("/DCTDecode");
        assertThatCode(() -> PdfGuard.preScan(saved)).doesNotThrowAnyException();
        List<SourceTable> tables = SourceFileReader.read(saved, "roll.pdf");
        assertThat(tables.get(0).rows().toString()).contains("G01").contains("60000");
    }

    @Test
    void noJpeg2000OrJbig2DecoderIsOnTheClasspath() {
        // PDFBox decodes JPXDecode and JBIG2Decode only through these ImageIO plugins. Without
        // them it allocates nothing for those streams, so PdfGuard has no size check for them.
        // Adding jai-imageio-jpeg2000 or jbig2-imageio needs one first: the SIZ marker (JPX) or
        // the page information segment (JBIG2) declares the raster the decoder allocates.
        assertThat(ImageIO.getImageReadersByFormatName("JPEG2000").hasNext()).isFalse();
        assertThat(ImageIO.getImageReadersByFormatName("JBIG2").hasNext()).isFalse();
    }

    // ------------------------------------------------------------------ several chains, one budget

    @Test
    void aLegitimatePdfWithSeveralFilterChainsAndMegabytesOfDataIsAllowed() throws IOException {
        Random random = new Random(3);
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            for (int p = 0; p < 30; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) { // FlateDecode
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 9);
                    cs.newLineAtOffset(40, 760);
                    for (int line = 0; line < 60; line++) {
                        cs.showText("Unit " + p + "-" + line + "    Tenant " + random.nextInt(100000)
                                + "    Rent " + random.nextInt(200000));
                        cs.newLineAtOffset(0, -12);
                    }
                    cs.endText();
                }
            }
            // ~2.5 MB of form data under [/ASCII85Decode /FlateDecode], ~1 MB under RunLength,
            // ~1 MB uncompressed: three more chains beside the pages' Flate.
            StringBuilder ops = new StringBuilder();
            while (ops.length() < 4 * 1024 * 1024) {
                ops.append(random.nextInt(600)).append(' ').append(random.nextInt(800)).append(" m ")
                        .append(random.nextInt(600)).append(' ').append(random.nextInt(800)).append(" l S\n");
            }
            byte[] drawing = ops.toString().getBytes(StandardCharsets.ISO_8859_1);
            COSArray a85Flate = new COSArray(List.of(COSName.ASCII85_DECODE, COSName.FLATE_DECODE));
            PDFormXObject a85 = new PDFormXObject(new PDStream(doc, new ByteArrayInputStream(drawing), a85Flate));
            PDFormXObject rl = new PDFormXObject(new PDStream(doc,
                    new ByteArrayInputStream(Arrays.copyOf(drawing, 1024 * 1024)), COSName.RUN_LENGTH_DECODE));
            PDFormXObject plain = new PDFormXObject(new PDStream(doc,
                    new ByteArrayInputStream(Arrays.copyOf(drawing, 1024 * 1024))));
            for (PDFormXObject form : List.of(a85, rl, plain)) {
                form.setBBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(600, 800));
                doc.getPage(0).getResources().add(form);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out, CompressParameters.NO_COMPRESSION);
            saved = out.toByteArray();
        }
        String latin = new String(saved, StandardCharsets.ISO_8859_1);
        assertThat(latin).contains("/ASCII85Decode").contains("/RunLengthDecode").contains("/FlateDecode");
        assertThat(saved.length).isBetween(2 * 1024 * 1024, (int) SourceFileReader.MAX_FILE_BYTES);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> PdfGuard.preScan(saved));
    }

    @Test
    void uncompressedPagesBesideARunLengthStreamAreAllowed() throws IOException {
        // Run-length decoding of plain text rarely meets its end-of-data byte (128), so under
        // the RunLength chain each page's text decodes on through every page after it.
        Random random = new Random(5);
        byte[] saved;
        try (PDDocument doc = new PDDocument()) {
            for (int p = 0; p < 66; p++) { // ~4.4 MB: refused before streams were bounded by their /Length
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page,
                        PDPageContentStream.AppendMode.OVERWRITE, false)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 9);
                    cs.newLineAtOffset(40, 760);
                    for (int line = 0; line < 1500; line++) {
                        cs.showText("Unit " + p + "-" + line + "    Rent " + random.nextInt(200000));
                        cs.newLineAtOffset(0, -0.5f);
                    }
                    cs.endText();
                }
            }
            byte[] logo = new byte[64 * 1024];
            random.nextBytes(logo);
            PDFormXObject rl = new PDFormXObject(new PDStream(doc, new ByteArrayInputStream(logo), COSName.RUN_LENGTH_DECODE));
            rl.setBBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(600, 800));
            doc.getPage(0).getResources().add(rl);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out, CompressParameters.NO_COMPRESSION);
            saved = out.toByteArray();
        }
        assertThat(new String(saved, StandardCharsets.ISO_8859_1)).contains("/RunLengthDecode");
        assertThat(saved.length).isBetween(2 * 1024 * 1024, (int) SourceFileReader.MAX_FILE_BYTES);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> PdfGuard.preScan(saved));
    }

    @Test
    void aStreamIsMeasuredPastAnEndstreamInsideItsDataWhenItsLengthSaysSo() {
        // A bomb whose compressed data holds "endstream" early, with no /Length: PDFBox stops
        // at that "endstream", so the stream is small. With an indirect /Length (whose value
        // could be hidden in an object stream) the scan cannot tell, and measures to the end.
        Deflater d = new Deflater(Deflater.NO_COMPRESSION);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        d.setInput("endstream".getBytes(StandardCharsets.ISO_8859_1));
        int n;
        while ((n = d.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH)) > 0) out.write(buf, 0, n);
        d.setLevel(Deflater.BEST_COMPRESSION);
        d.setInput(new byte[17 * 1024 * 1024]);
        d.finish();
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        byte[] data = out.toByteArray();
        refused(pdf(streamObject("<< /Filter /FlateDecode /Length 9 0 R >>", data)), PdfGuard.TOO_MUCH_DATA);
        // A /Length written as a real number is still a length.
        refused(pdf(streamObject("<< /Filter /FlateDecode /Length " + data.length + ".0 >>", data)),
                PdfGuard.TOO_MUCH_DATA);
    }
}
