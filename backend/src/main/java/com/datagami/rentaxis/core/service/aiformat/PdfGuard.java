package com.datagami.rentaxis.core.service.aiformat;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The limits a PDF upload has to clear before and while PDFBox reads it.
 *
 * <p><b>Why.</b> PDFBox decodes every compressed stream it touches into an in-memory
 * buffer with no size limit (the stream cache passed to the loader is not used for
 * decoding), so a 5 MB file whose content stream is gigabytes of deflated zeros takes
 * the heap — and with it the whole multi-tenant backend. And while a page's text is
 * extracted every glyph becomes an object of a few hundred bytes, so a page that shows
 * millions of characters does the same without any compression at all.</p>
 *
 * <p><b>Before loading</b>, {@link #preScan} walks the raw file for every
 * {@code stream … endstream}, decodes each through PDFBox's own filters into a
 * counter (nothing kept), and refuses the file when any one stream or all of them
 * together decode to more than a text PDF ever needs. Images are skipped: text
 * extraction never decodes them. An encrypted PDF is refused, because its streams can
 * only be measured after decryption, which happens inside the loader.</p>
 *
 * <p><b>While extracting</b>, {@link BoundedTextStripper} stops at a glyph count and a
 * graphics-state nesting depth.</p>
 */
final class PdfGuard {

    /** One stream decoded: a large embedded font is a few MB; a page's content far less. */
    static final long MAX_STREAM_DECODED_BYTES = 16L * 1024 * 1024;
    /** Every stream together. */
    static final long MAX_TOTAL_DECODED_BYTES = 64L * 1024 * 1024;
    /** Nested graphics states ("q" without "Q"); each is a full copy of the state. */
    static final int MAX_GRAPHICS_DEPTH = 1000;

    static final String TOO_MUCH_DATA =
            "This PDF unpacks to far more data than a text PDF holds; upload the spreadsheet it came from";
    static final String TOO_MUCH_TEXT =
            "This PDF holds more text than a portfolio needs; split it, or upload the spreadsheet it came from";
    static final String ENCRYPTED =
            "This PDF is protected; save an unprotected copy, or upload the spreadsheet it came from";
    static final String UNSUPPORTED_COMPRESSION =
            "This PDF uses a compression this reader does not open; upload the spreadsheet it came from";

    private static final byte[] STREAM = "stream".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENDSTREAM = "endstream".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern FILTER = Pattern.compile(
            "/Filter\\s*(\\[[^\\]]*\\]|/[^\\s/\\[\\]<>()]+|\\d+\\s+\\d+\\s+R)");
    private static final Pattern NAME = Pattern.compile("/([^\\s/\\[\\]<>()]+)");
    private static final Pattern IMAGE = Pattern.compile("/Subtype\\s*/Image\\b");
    private static final Pattern ENCRYPT = Pattern.compile("/Encrypt\\s*(\\d+\\s+\\d+\\s+R|<<)");
    private static final Map<String, String> ABBREVIATIONS = Map.of(
            "Fl", "FlateDecode", "LZW", "LZWDecode", "A85", "ASCII85Decode", "AHx", "ASCIIHexDecode",
            "RL", "RunLengthDecode", "DCT", "DCTDecode", "CCF", "CCITTFaxDecode");
    /** Image codecs: text extraction never decodes these, so neither does the scan. */
    private static final Set<String> IMAGE_FILTERS = Set.of("DCTDecode", "JPXDecode", "CCITTFaxDecode", "JBIG2Decode");
    /** How far back from a {@code stream} keyword its dictionary is looked for. */
    private static final int DICT_WINDOW = 8 * 1024;

    /** A limit hit while reading; mapped to {@link AiFormatException.Reason#BAD_FILE} by the reader. */
    static final class LimitExceeded extends RuntimeException {
        LimitExceeded(String message) {
            super(message, null, false, false);
        }
    }

    private PdfGuard() {
    }

    /** Refuses (BAD_FILE) a PDF whose streams decode to too much, or that is encrypted. */
    static void preScan(byte[] pdf) {
        String latin = new String(pdf, StandardCharsets.ISO_8859_1);
        if (ENCRYPT.matcher(latin).find()) throw AiFormatException.badFile(ENCRYPTED);
        long[] total = {0};
        int i = 0;
        while ((i = indexOf(pdf, STREAM, i)) >= 0) {
            int keyword = i;
            i += STREAM.length;
            if (keyword >= 3 && pdf[keyword - 3] == 'e' && pdf[keyword - 2] == 'n' && pdf[keyword - 1] == 'd') continue;
            int data = i;
            if (data < pdf.length && pdf[data] == '\r') data++;
            if (data < pdf.length && pdf[data] == '\n') data++;
            if (data == i) continue; // "stream" inside some other token, not the keyword
            int end = indexOf(pdf, ENDSTREAM, data);
            if (end < 0) end = pdf.length;
            i = end;

            String dict = dictionaryBefore(latin, keyword);
            if (IMAGE.matcher(dict).find()) continue;
            List<String> filters = filters(dict);
            if (filters.isEmpty()) continue; // stored as is: no bigger than the file
            measure(pdf, data, end, filters, total);
        }
    }

    private static void measure(byte[] pdf, int from, int to, List<String> filters, long[] total) {
        InputStream in = new ByteArrayInputStream(pdf, from, to - from);
        for (int f = 0; f < filters.size(); f++) {
            String name = filters.get(f);
            if (IMAGE_FILTERS.contains(name)) return;
            Filter filter;
            try {
                filter = FilterFactory.INSTANCE.getFilter(name);
            } catch (IOException e) {
                return; // a filter PDFBox does not know: it will fail to read the stream itself
            }
            boolean last = f == filters.size() - 1 || IMAGE_FILTERS.contains(filters.get(f + 1));
            OutputStream out = last ? new CountingSink(total) : new BoundedBuffer();
            try {
                filter.decode(in, out, new COSDictionary(), 0);
            } catch (IOException e) {
                return; // corrupt: PDFBox will refuse or skip it, decoding no more than we did
            }
            if (last) return;
            in = new ByteArrayInputStream(((BoundedBuffer) out).toByteArray());
        }
    }

    /** The dictionary text in front of a stream keyword: from its "obj" (or the window's start). */
    private static String dictionaryBefore(String latin, int keyword) {
        int from = Math.max(0, keyword - DICT_WINDOW);
        int obj = latin.lastIndexOf("obj", keyword);
        if (obj >= from) from = obj;
        return latin.substring(from, keyword);
    }

    private static List<String> filters(String dict) {
        Matcher m = FILTER.matcher(dict);
        String spec = null;
        while (m.find()) spec = m.group(1); // the last /Filter before the keyword is this stream's
        List<String> out = new ArrayList<>();
        if (spec == null) return out;
        if (spec.endsWith("R")) throw AiFormatException.badFile(UNSUPPORTED_COMPRESSION);
        Matcher n = NAME.matcher(spec);
        while (n.find()) out.add(ABBREVIATIONS.getOrDefault(n.group(1), n.group(1)));
        return out;
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** Counts a stream's decoded bytes against the per-stream and whole-file limits; keeps none. */
    private static final class CountingSink extends OutputStream {
        private final long[] total;
        private long stream;

        CountingSink(long[] total) {
            this.total = total;
        }

        @Override
        public void write(int b) {
            add(1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            add(len);
        }

        private void add(long n) {
            stream += n;
            total[0] += n;
            if (stream > MAX_STREAM_DECODED_BYTES || total[0] > MAX_TOTAL_DECODED_BYTES) {
                throw AiFormatException.badFile(TOO_MUCH_DATA);
            }
        }
    }

    /** An intermediate stage of a filter chain, held in memory up to the per-stream limit. */
    private static final class BoundedBuffer extends ByteArrayOutputStream {
        @Override
        public synchronized void write(int b) {
            check(1);
            super.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            check(len);
            super.write(b, off, len);
        }

        private void check(int n) {
            if ((long) size() + n > MAX_STREAM_DECODED_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
        }
    }

    /**
     * {@link PDFTextStripper} that stops at {@code maxGlyphs} glyphs (across every page it
     * reads) and at {@link #MAX_GRAPHICS_DEPTH} nested graphics states.
     */
    static final class BoundedTextStripper extends PDFTextStripper {
        private final int maxGlyphs;
        private int glyphs;

        BoundedTextStripper(int maxGlyphs) {
            this.maxGlyphs = maxGlyphs;
        }

        @Override
        protected void processTextPosition(TextPosition text) {
            if (++glyphs > maxGlyphs) throw new LimitExceeded(TOO_MUCH_TEXT);
            super.processTextPosition(text);
        }

        @Override
        public void saveGraphicsState() {
            if (getGraphicsStackSize() >= MAX_GRAPHICS_DEPTH) throw new LimitExceeded(TOO_MUCH_DATA);
            super.saveGraphicsState();
        }
    }
}
