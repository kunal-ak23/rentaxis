package com.datagami.rentaxis.core.service.aiformat;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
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
}
