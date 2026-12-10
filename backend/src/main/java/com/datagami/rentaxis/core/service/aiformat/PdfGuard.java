package com.datagami.rentaxis.core.service.aiformat;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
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
 * <p><b>Before loading</b>, {@link #preScan} finds every {@code stream} keyword in the
 * raw file and decodes what follows it through PDFBox's own filters into a counter
 * (nothing kept), under every filter chain the file names, and refuses the file when
 * any one stream or all of them together decode to more than a text PDF ever needs.
 * The scan never decides which dictionary a stream has (strings, comments, nested
 * dictionaries and padding can all mislead a scan); it over-measures instead, which is
 * safe where a wrong guess is not. Image codecs are not decoded: text extraction skips
 * image XObjects. An encrypted PDF is refused, because its streams can only be measured
 * after decryption, which happens inside the loader. The scan's own work is bounded:
 * stream keywords, distinct chains, bytes read and bytes decoded all have caps.</p>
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
    /** Stream keywords in one file; a text PDF of {@link SourceFileReader#MAX_PDF_PAGES} pages has far fewer. */
    static final int MAX_STREAMS = 20_000;
    /** Distinct filter chains named in one file; a text PDF names one or two. */
    static final int MAX_FILTER_CHAINS = 16;
    /** Raw bytes all decodes together may read (each reads on to its own end of data). */
    static final long MAX_TOTAL_READ_BYTES = 256L * 1024 * 1024;

    static final String TOO_MUCH_DATA =
            "This PDF unpacks to far more data than a text PDF holds; upload the spreadsheet it came from";
    static final String TOO_MUCH_TEXT =
            "This PDF holds more text than a portfolio needs; split it, or upload the spreadsheet it came from";
    static final String ENCRYPTED =
            "This PDF is protected; save an unprotected copy, or upload the spreadsheet it came from";
    static final String UNSUPPORTED_COMPRESSION =
            "This PDF uses a compression this reader does not open; upload the spreadsheet it came from";
    static final String TOO_COMPLEX =
            "This PDF is built from far more parts than a text PDF has; upload the spreadsheet it came from";

    private static final byte[] STREAM = "stream".getBytes(StandardCharsets.US_ASCII);
    /** What follows a /Filter key: an array, a name or an indirect reference, with comments allowed as PDFBox allows them. */
    private static final Pattern FILTER_VALUE = Pattern.compile(
            "(?:\\s|%[^\\r\\n]*)*(\\[(?:[^\\]%]|%[^\\r\\n]*)*\\]|/[^\\s/\\[\\]<>(){}%]+|\\d+\\s+\\d+\\s+R)");
    /** How far past a /Filter key its value is looked for; a real one is a few dozen characters. */
    private static final int MAX_FILTER_SPEC = 1024;
    private static final Pattern COMMENT = Pattern.compile("%[^\\r\\n]*");
    private static final Pattern INDIRECT = Pattern.compile("\\d+\\s+\\d+\\s+R");
    private static final Pattern NAME = Pattern.compile("/([^\\s/\\[\\]<>(){}%]+)");
    private static final Pattern NAME_ESCAPE = Pattern.compile("#([0-9A-Fa-f]{2})");
    private static final Pattern ENCRYPT = Pattern.compile("/Encrypt\\s*(\\d+\\s+\\d+\\s+R|<<)");
    private static final Map<String, String> ABBREVIATIONS = Map.of(
            "Fl", "FlateDecode", "LZW", "LZWDecode", "A85", "ASCII85Decode", "AHx", "ASCIIHexDecode",
            "RL", "RunLengthDecode", "DCT", "DCTDecode", "CCF", "CCITTFaxDecode");
    /** Image codecs: text extraction never decodes these, so neither does the scan. */
    private static final Set<String> IMAGE_FILTERS = Set.of("DCTDecode", "JPXDecode", "CCITTFaxDecode", "JBIG2Decode");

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
        String names = decodeNameEscapes(new String(pdf, StandardCharsets.ISO_8859_1));
        if (ENCRYPT.matcher(names).find()) throw AiFormatException.badFile(ENCRYPTED);
        List<List<String>> chains = filterChains(names);
        Budget budget = new Budget();
        int streams = 0;
        int i = 0;
        // Every "stream" but an "endstream" counts as a keyword, even inside another
        // stream's data or a name such as /Upstream: skipping ahead to an "endstream"
        // could step over the real keyword that follows a decoy.
        while ((i = indexOf(pdf, STREAM, i)) >= 0) {
            int keyword = i;
            i += STREAM.length;
            if (keyword >= 3 && pdf[keyword - 3] == 'e' && pdf[keyword - 2] == 'n' && pdf[keyword - 1] == 'd') continue;
            if (++streams > MAX_STREAMS) throw AiFormatException.badFile(TOO_COMPLEX);
            int data = dataStart(pdf, i);
            for (List<String> chain : chains) measure(pdf, data, chain, budget);
        }
    }

    /**
     * Where PDFBox starts a stream's data: after the keyword, any spaces, then a CR, LF
     * or CRLF if one follows. With no line break the data starts right after the spaces
     * (PDFBox reads such a stream too, so it is measured too).
     */
    private static int dataStart(byte[] pdf, int afterKeyword) {
        int d = afterKeyword;
        while (d < pdf.length && pdf[d] == ' ') d++;
        if (d < pdf.length && pdf[d] == '\r') {
            d++;
            if (d < pdf.length && pdf[d] == '\n') d++;
        } else if (d < pdf.length && pdf[d] == '\n') {
            d++;
        }
        return d;
    }

    /**
     * Decodes one stream through one filter chain, counting. The input runs to the end of
     * the file, not to the first raw "endstream" (compressed data can contain those
     * bytes): each filter stops at its own end of data, and the shared {@link Budget}
     * bounds the work however much of the file a filter reads.
     */
    private static void measure(byte[] pdf, int from, List<String> chain, Budget budget) {
        InputStream in = new CountingInput(new ByteArrayInputStream(pdf, from, pdf.length - from), budget);
        for (int f = 0; f < chain.size(); f++) {
            Filter filter;
            try {
                filter = FilterFactory.INSTANCE.getFilter(chain.get(f));
            } catch (IOException e) {
                return; // a filter PDFBox does not know: it will fail to read the stream itself
            }
            boolean last = f == chain.size() - 1;
            OutputStream out = last ? new CountingSink(budget) : new BoundedBuffer(budget);
            try {
                filter.decode(in, out, new COSDictionary(), 0);
            } catch (IOException e) {
                return; // corrupt: PDFBox will refuse or skip it, decoding no more than we did
            }
            if (last) return;
            in = new ByteArrayInputStream(((BoundedBuffer) out).toByteArray());
        }
    }

    /**
     * Every distinct filter chain the file names anywhere, each cut at its first image
     * codec (text extraction never decodes past one). Every stream is measured under each:
     * which dictionary a stream really has is PDFBox's to decide (strings, comments,
     * nested dictionaries and padding can all hide it from a scan), and over-measuring a
     * stream is safe where under-measuring is not. A text PDF names one or two chains. A
     * /Filter key whose value cannot be read is refused rather than skipped.
     */
    private static List<List<String>> filterChains(String names) {
        Set<List<String>> chains = new LinkedHashSet<>();
        Matcher m = FILTER_VALUE.matcher(names);
        int at = 0;
        while ((at = names.indexOf("/Filter", at)) >= 0) {
            at += "/Filter".length();
            if (at < names.length() && isRegular(names.charAt(at))) continue; // a longer name, e.g. /FilterType
            m.region(at, Math.min(names.length(), at + MAX_FILTER_SPEC));
            if (!m.lookingAt()) throw AiFormatException.badFile(UNSUPPORTED_COMPRESSION);
            String spec = COMMENT.matcher(m.group(1)).replaceAll(" ");
            if (INDIRECT.matcher(spec).find()) throw AiFormatException.badFile(UNSUPPORTED_COMPRESSION);
            List<String> chain = new ArrayList<>();
            Matcher n = NAME.matcher(spec);
            while (n.find()) {
                String name = ABBREVIATIONS.getOrDefault(n.group(1), n.group(1));
                if (IMAGE_FILTERS.contains(name)) break;
                chain.add(name);
            }
            if (chain.isEmpty()) continue;
            chains.add(List.copyOf(chain));
            if (chains.size() > MAX_FILTER_CHAINS) throw AiFormatException.badFile(TOO_COMPLEX);
        }
        return new ArrayList<>(chains);
    }

    /** A character that continues a name: not white space and not a PDF delimiter. */
    private static boolean isRegular(char c) {
        return !Character.isWhitespace(c) && c != 0 && "()<>[]{}/%".indexOf(c) < 0;
    }

    /** {@code #xx} in a name is the byte xx ({@code /Filt#65r} is {@code /Filter}); PDFBox decodes them. */
    private static String decodeNameEscapes(String latin) {
        if (latin.indexOf('#') < 0) return latin;
        return NAME_ESCAPE.matcher(latin).replaceAll(r -> Matcher.quoteReplacement(
                String.valueOf((char) Integer.parseInt(r.group(1), 16))));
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

    /** What the whole scan has spent: raw bytes read, and bytes decoded at every stage of every chain. */
    private static final class Budget {
        private long read;
        private long decoded;

        void read(long n) {
            read += n;
            if (read > MAX_TOTAL_READ_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
        }

        void decoded(long n) {
            decoded += n;
            if (decoded > MAX_TOTAL_DECODED_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
        }
    }

    /** The raw bytes a filter reads, counted against the budget. */
    private static final class CountingInput extends FilterInputStream {
        private final Budget budget;

        CountingInput(InputStream in, Budget budget) {
            super(in);
            this.budget = budget;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) budget.read(1);
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) budget.read(n);
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) budget.read(skipped);
            return skipped;
        }
    }

    /** Counts a stream's decoded bytes against the per-stream and whole-file limits; keeps none. */
    private static final class CountingSink extends OutputStream {
        private final Budget budget;
        private long stream;

        CountingSink(Budget budget) {
            this.budget = budget;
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
            if (stream > MAX_STREAM_DECODED_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
            budget.decoded(n);
        }
    }

    /**
     * An intermediate stage of a filter chain, held in memory up to the per-stream limit
     * and counted against the whole-file one: a stage the next filter rejects is still work.
     */
    private static final class BoundedBuffer extends ByteArrayOutputStream {
        private final Budget budget;

        BoundedBuffer(Budget budget) {
            this.budget = budget;
        }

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
            budget.decoded(n);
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
