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
import java.util.Arrays;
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
 * raw file and decodes what follows it, up to the latest end PDFBox could give its data
 * ({@link StreamEnds}), through PDFBox's own filters into a counter (nothing kept),
 * under every filter chain the file names, and refuses the file when
 * any one stream or all of them together decode to more than a text PDF ever needs.
 * The scan never decides which dictionary a stream has (strings, comments, nested
 * dictionaries and padding can all mislead a scan); it over-measures instead, which is
 * safe where a wrong guess is not. Image codecs are not decoded: text extraction skips
 * image XObjects. An encrypted PDF is refused, because its streams can only be measured
 * after decryption, which happens inside the loader. The scan's own work is bounded:
 * stream keywords, distinct chains, bytes read and bytes decoded all have caps.</p>
 *
 * <p><b>Sizes a file declares.</b> Some decoders allocate a buffer from a size the file
 * states rather than from the data, so a few bytes can demand gigabytes. PDFBox still
 * runs an image codec when the stream is a page's contents, a font or an object stream.
 * So {@link #checkDeclaredSizes} reads, anywhere in the file, the sizes those decoders
 * use, and refuses one that is too large or cannot be read:</p>
 * <ul>
 *   <li>CCITTFaxDecode allocates {@code (Columns+7)/8 × rows} bytes, where rows is
 *       {@code /Rows} or the stream's {@code /Height} ({@code /H}), plus two int arrays
 *       of {@code Columns} entries. Only checked when the file names the filter;</li>
 *   <li>a {@code /Predictor} of 2 or more allocates two rows of
 *       {@code Columns × Colors × BitsPerComponent / 8} bytes, for any filter that
 *       takes one (Flate, LZW);</li>
 *   <li>a {@code /DecodeParms} that is an indirect reference is refused: its values
 *       could sit in a compressed object stream, out of the scan's sight.</li>
 * </ul>
 * <p>DCTDecode allocates a raster of {@code width × height × components} bytes from the
 * JPEG's frame header (SOF). {@link JpegSniffer} follows the JPEG markers the way the
 * JDK's reader does, in every stream's raw bytes and in what every non-image chain
 * decodes to, and refuses a frame too large. JPXDecode and JBIG2Decode need ImageIO
 * plugins (jai-imageio-jpeg2000, jbig2-imageio) that are not on the classpath, so
 * PDFBox cannot decode them and allocates nothing for them; {@code PdfGuardTest} fails
 * if a plugin appears, so that a size check is added with it.</p>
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
    /** CCITTFaxDecode's declared bitmap, {@code (Columns+7)/8 × rows} bytes: the per-stream limit. */
    static final long MAX_CCITT_BYTES = MAX_STREAM_DECODED_BYTES;
    /** CCITTFaxDecode's /Columns: it also sizes two int arrays. A 600 dpi A0 scan is about 20,000. */
    static final long MAX_CCITT_COLUMNS = 1L << 16;
    /** CCITTFaxDecode's /Columns when no /DecodeParms gives one (PDFBox's default). */
    static final long CCITT_DEFAULT_COLUMNS = 1728;
    /** One predictor row, {@code Columns × Colors × BitsPerComponent / 8} bytes; PDFBox allocates two. */
    static final long MAX_PREDICTOR_ROW_BYTES = 1024 * 1024;
    /** A JPEG frame's {@code width × height × components}: the bytes of the raster the reader allocates. */
    static final long MAX_JPEG_SAMPLES = 64L * 1024 * 1024;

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
    private static final byte[] ENDSTREAM = "endstream".getBytes(StandardCharsets.US_ASCII);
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
    /** The end of a name: white space (NUL included) or a delimiter. */
    private static final String NAME_END = "(?=[\\s\\x00/\\[\\]<>(){}%]|$)";
    /** The keys whose values size a decoder's buffers. */
    private static final Pattern SIZE_KEY = Pattern.compile(
            "/(Columns|Rows|Height|H|Colors|BitsPerComponent|Predictor)" + NAME_END);
    private static final Pattern DECODE_PARMS_KEY = Pattern.compile("/(DecodeParms|DP)" + NAME_END);
    private static final Pattern LENGTH_KEY = Pattern.compile("/Length" + NAME_END);
    private static final Pattern CCITT_NAME = Pattern.compile("/(CCITTFaxDecode|CCF)" + NAME_END);
    private static final Pattern WHITE_OR_COMMENT = Pattern.compile("(?:[\\s\\x00]|%[^\\r\\n]*)*");
    private static final Pattern INDIRECT_AT = Pattern.compile("\\d+[\\s\\x00]+\\d+[\\s\\x00]+R" + NAME_END);
    private static final Pattern INTEGER_AT = Pattern.compile("[+-]?\\d+(?![\\d.])");
    private static final Pattern REAL_AT = Pattern.compile("[+-]?(?:\\d+\\.\\d*|\\.\\d+)");
    /** How far an array of /DecodeParms is read; a real one is a few dozen characters. */
    private static final int MAX_PARMS_ARRAY = 4096;
    /**
     * Characters all value reads together may step over (white space, comments, arrays):
     * keys inside one long comment would otherwise each read on to its end.
     */
    static final long MAX_VALUE_SCAN_CHARS = 4L * 1024 * 1024;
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

    /**
     * Refuses (BAD_FILE) a PDF whose streams decode to too much, that declares a decoder
     * buffer too large (or one the scan cannot read), or that is encrypted.
     */
    static void preScan(byte[] pdf) {
        String names = decodeNameEscapes(new String(pdf, StandardCharsets.ISO_8859_1));
        if (ENCRYPT.matcher(names).find()) throw AiFormatException.badFile(ENCRYPTED);
        checkDeclaredSizes(names);
        List<List<String>> chains = filterChains(names);
        StreamEnds ends = new StreamEnds(pdf, names);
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
            int end = ends.latestEnd(data);
            sniffRawJpeg(pdf, data, end, budget);
            for (List<String> chain : chains) measure(pdf, data, end, chain, budget);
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
     * The latest a stream's data can end, by PDFBox's rule (COSParser.parseCOSStream): at
     * its start plus its /Length when that length is valid (the data may then hold the
     * bytes "endstream"), else at the first "endstream" or "endobj" after its start. So no
     * stream's data runs past {@code max(first "endstream" after it, start + the largest
     * /Length in the file)}. Without that bound every stream would be decoded to the end of
     * the file under every chain, and a long run of plain text (which run-length decoding,
     * for one, reads straight through) would be counted once for each stream before it.
     * When a /Length cannot be read here (an indirect one, whose value may be in a
     * compressed object stream), streams run to the end of the file as before.
     */
    private static final class StreamEnds {
        private final int[] endstreams;
        private final int count;
        private final int fileLength;
        /** The largest valid /Length, or -1 when some /Length cannot be read here. */
        private final long maxLength;
        private int next;

        StreamEnds(byte[] pdf, String names) {
            fileLength = pdf.length;
            int[] found = new int[64];
            int n = 0;
            int at = 0;
            while ((at = indexOf(pdf, ENDSTREAM, at)) >= 0) {
                if (n == found.length) found = Arrays.copyOf(found, n * 2);
                found[n++] = at;
                at += ENDSTREAM.length;
            }
            endstreams = found;
            count = n;
            maxLength = maxLength(names, pdf.length);
        }

        private static long maxLength(String names, int fileLength) {
            ValueReader reader = new ValueReader(names);
            Matcher key = LENGTH_KEY.matcher(names);
            long max = 0;
            while (key.find()) {
                Value v = reader.valueAt(key.end());
                // PDFBox reads a direct number (a real by its integer part). Zero, negative or
                // past the end of the file is invalid, and PDFBox looks for "endstream" instead.
                if (v.kind() == Kind.INTEGER || v.kind() == Kind.OTHER_NUMBER) {
                    if (v.number() > 0 && v.number() <= fileLength) max = Math.max(max, v.number());
                } else {
                    return -1;
                }
            }
            return max;
        }

        /** The latest end of the data starting at {@code data}; called with {@code data} ascending. */
        int latestEnd(int data) {
            if (maxLength < 0) return fileLength;
            while (next < count && endstreams[next] < data) next++;
            long firstEndstream = next < count ? endstreams[next] : fileLength;
            return (int) Math.min(fileLength, Math.max(firstEndstream, data + maxLength));
        }
    }

    /**
     * Decodes one stream through one filter chain, counting. The input runs to the latest
     * end its data can have ({@link StreamEnds}), not to the first raw "endstream"
     * (compressed data can contain those bytes): each filter stops at its own end of data
     * or there, and the shared {@link Budget} bounds the work however much a filter reads.
     */
    private static void measure(byte[] pdf, int from, int to, List<String> chain, Budget budget) {
        InputStream in = new CountingInput(new ByteArrayInputStream(pdf, from, Math.max(0, to - from)), budget);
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
     * A stream whose raw data is a JPEG (DCTDecode first in its chain): its frame header is
     * checked. Every byte the sniffer steps over counts as read.
     */
    private static void sniffRawJpeg(byte[] pdf, int from, int to, Budget budget) {
        JpegSniffer jpeg = new JpegSniffer();
        int at = from;
        while (at < to && !jpeg.done()) {
            int used = jpeg.feed(pdf, at, to - at);
            budget.read(used);
            at += used;
        }
    }

    // ------------------------------------------------------------------ sizes the file declares

    /** A value read after a key: a direct integer, or what kind of thing it is otherwise. */
    private enum Kind { INTEGER, INDIRECT, NAME, OTHER_NUMBER, OTHER, UNREADABLE }

    private record Value(Kind kind, long number) {
    }

    /**
     * Refuses a file that declares a decoder buffer too large (see the class comment), or
     * whose declared size cannot be read here. Every value of each key anywhere in the file
     * counts, whichever dictionary it is in: over-measuring is safe, guessing is not.
     */
    static void checkDeclaredSizes(String names) {
        ValueReader reader = new ValueReader(names);
        Matcher parms = DECODE_PARMS_KEY.matcher(names);
        while (parms.find()) reader.checkDecodeParmsDirect(parms.end());

        long columns = 0, rows = 0, colors = 0, bits = 0;
        boolean badColumns = false, badRows = false, badHeight = false, badColors = false, badBits = false;
        boolean predictor = false;
        Matcher key = SIZE_KEY.matcher(names);
        while (key.find()) {
            Value v = reader.valueAt(key.end());
            if (v.kind() == Kind.UNREADABLE) throw AiFormatException.badFile(TOO_COMPLEX);
            boolean count = v.kind() == Kind.INTEGER && v.number() >= 0;
            switch (key.group(1)) {
                case "Predictor" -> {
                    // PDFBox reads a name as "no predictor"; anything else it might read as a number.
                    if (v.kind() == Kind.INTEGER) predictor |= v.number() > 1;
                    else if (v.kind() != Kind.NAME) throw AiFormatException.badFile(TOO_COMPLEX);
                }
                case "Columns" -> {
                    if (count) columns = Math.max(columns, v.number());
                    else badColumns = true;
                }
                case "Rows" -> {
                    if (count) rows = Math.max(rows, v.number());
                    else badRows = true;
                }
                case "Height", "H" -> {
                    // A stream's /Height stands in for /Rows. /H is also an annotation's highlight
                    // mode and a glyph name: PDFBox reads a name as 0, a real as its integer part,
                    // and a negative height never wins over /Rows. So only a reference is unreadable.
                    if (v.kind() == Kind.INTEGER || v.kind() == Kind.OTHER_NUMBER) {
                        if (v.number() > 0) rows = Math.max(rows, v.number());
                    } else if (v.kind() == Kind.INDIRECT) {
                        badHeight = true;
                    }
                }
                case "Colors" -> {
                    if (count) colors = Math.max(colors, v.number());
                    else badColors = true;
                }
                default -> { // BitsPerComponent
                    if (count) bits = Math.max(bits, v.number());
                    else badBits = true;
                }
            }
        }

        if (CCITT_NAME.matcher(names).find()) {
            if (badColumns || badRows || badHeight) throw AiFormatException.badFile(TOO_COMPLEX);
            long cols = Math.max(columns, CCITT_DEFAULT_COLUMNS);
            if (cols > MAX_CCITT_COLUMNS) throw AiFormatException.badFile(TOO_MUCH_DATA);
            if (product((cols + 7) / 8, rows) > MAX_CCITT_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
        }
        if (predictor) {
            if (badColumns || badColors || badBits) throw AiFormatException.badFile(TOO_COMPLEX);
            // PDFBox: colors capped at 32, defaults Colors 1, BitsPerComponent 8, Columns 1.
            long bitsPerRow = product(product(Math.max(columns, 1), Math.min(Math.max(colors, 1), 32)),
                    Math.max(bits, 8));
            if ((bitsPerRow + 7) / 8 > MAX_PREDICTOR_ROW_BYTES) throw AiFormatException.badFile(TOO_MUCH_DATA);
        }
    }

    /** Reads values after keys, within a budget for what all reads together step over. */
    private static final class ValueReader {
        private final String s;
        private long spent;

        ValueReader(String s) {
            this.s = s;
        }

        private void spend(long n) {
            spent += n;
            if (spent > MAX_VALUE_SCAN_CHARS) throw AiFormatException.badFile(TOO_COMPLEX);
        }

        /** A /DecodeParms value must be in the file's plain text: a dictionary, null, or an array of those. */
        void checkDecodeParmsDirect(int afterKey) {
            Value v = valueAt(afterKey);
            if (v.kind() == Kind.INDIRECT || v.kind() == Kind.UNREADABLE) throw AiFormatException.badFile(TOO_COMPLEX);
            int at = skipWhiteAndComments(afterKey);
            if (at >= s.length() || s.charAt(at) != '[') return;
            // An array: no reference at its top level (one inside a dictionary, such as
            // /JBIG2Globals, is that dictionary's business, and its size keys are read anyway).
            int depth = 0;
            int end = Math.min(s.length(), at + MAX_PARMS_ARRAY);
            int i = at + 1;
            try {
                while (i < end) {
                    i = skipWhiteAndComments(i, end);
                    if (i >= end) break;
                    char c = s.charAt(i);
                    if (c == ']' && depth == 0) return;
                    if (c == '<' && i + 1 < end && s.charAt(i + 1) == '<') {
                        depth++;
                        i += 2;
                    } else if (c == '>' && i + 1 < end && s.charAt(i + 1) == '>') {
                        if (--depth < 0) break;
                        i += 2;
                    } else if (c == '(') {
                        i = skipLiteralString(i, end);
                    } else if (depth == 0 && INDIRECT_AT.matcher(s).region(i, end).lookingAt()) {
                        throw AiFormatException.badFile(TOO_COMPLEX);
                    } else {
                        i++;
                    }
                }
            } finally {
                spend(Math.min(i, end) - at);
            }
            throw AiFormatException.badFile(TOO_COMPLEX); // an array this scan cannot read to its end
        }

        /** The index after a literal string starting at {@code open}: nested parentheses balance, a backslash escapes. */
        private int skipLiteralString(int open, int end) {
            int depth = 0;
            for (int i = open; i < end; i++) {
                char c = s.charAt(i);
                if (c == '\\') {
                    i++;
                } else if (c == '(') {
                    depth++;
                } else if (c == ')' && --depth == 0) {
                    return i + 1;
                }
            }
            return end;
        }

        private int skipWhiteAndComments(int from) {
            return skipWhiteAndComments(from, Math.min(s.length(), from + MAX_FILTER_SPEC));
        }

        private int skipWhiteAndComments(int from, int limit) {
            Matcher m = WHITE_OR_COMMENT.matcher(s).region(from, limit);
            int to = m.lookingAt() ? m.end() : from;
            spend(to - from);
            return to;
        }

        /** What follows a key, after white space and comments; UNREADABLE when they run past {@link #MAX_FILTER_SPEC}. */
        Value valueAt(int afterKey) {
            int limit = Math.min(s.length(), afterKey + MAX_FILTER_SPEC);
            int at = skipWhiteAndComments(afterKey, limit);
            if (at >= s.length()) return new Value(Kind.OTHER, 0);
            if (at >= limit) return new Value(Kind.UNREADABLE, 0);
            int end = Math.min(s.length(), at + 64);
            if (INDIRECT_AT.matcher(s).region(at, end).lookingAt()) return new Value(Kind.INDIRECT, 0);
            Matcher n = INTEGER_AT.matcher(s).region(at, end);
            if (n.lookingAt()) {
                String digits = n.group();
                long value;
                try {
                    value = Long.parseLong(digits.startsWith("+") ? digits.substring(1) : digits);
                } catch (NumberFormatException e) {
                    value = digits.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE; // too long: past any limit
                }
                return new Value(Kind.INTEGER, value);
            }
            char c = s.charAt(at);
            if (c == '/') return new Value(Kind.NAME, 0);
            Matcher r = REAL_AT.matcher(s).region(at, end);
            if (r.lookingAt()) {
                double d = Double.parseDouble(r.group());
                return new Value(Kind.OTHER_NUMBER, d >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) Math.floor(d));
            }
            if (c == '+' || c == '-' || c == '.' || Character.isDigit(c)) return new Value(Kind.OTHER_NUMBER, 0);
            return new Value(Kind.OTHER, 0);
        }
    }

    /** {@code a × b} for non-negative values, saturating at {@link Long#MAX_VALUE}. */
    private static long product(long a, long b) {
        try {
            return Math.multiplyExact(a, b);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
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

    /**
     * Counts a stream's decoded bytes against the per-stream and whole-file limits, and
     * checks them as the input of a DCTDecode that may follow; keeps none.
     */
    private static final class CountingSink extends OutputStream {
        private final Budget budget;
        private final JpegSniffer jpeg = new JpegSniffer();
        private long stream;

        CountingSink(Budget budget) {
            this.budget = budget;
        }

        @Override
        public void write(int b) {
            add(1);
            jpeg.feedByte(b & 0xFF);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            add(len);
            int at = off;
            while (at < off + len && !jpeg.done()) at += jpeg.feed(b, at, off + len - at);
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
     * Follows a JPEG's markers to its frame headers (SOFn) the way the JDK's reader does
     * (libjpeg's marker reader, plus the reader's search for a next image after a
     * tables-only one), and refuses a frame whose {@code width × height × components}
     * exceeds {@link #MAX_JPEG_SAMPLES}: the reader allocates that raster before it reads
     * any image data. Fed in pieces; linear in what it is fed.
     *
     * <ul>
     *   <li>DCTDecode skips one leading LF; the reader then needs SOI (FF D8) at once;</li>
     *   <li>between markers, libjpeg skips any bytes that are not FF, then FF fill bytes;
     *       FF 00 is skipped as well;</li>
     *   <li>SOF (C0–CF but C4, C8, CC) is checked; any marker with a length is skipped by
     *       it; RSTn and TEM have none;</li>
     *   <li>SOS starts the image data: the frame is known by then, so the walk ends;</li>
     *   <li>EOI before SOS (a tables-only image): the reader looks for the next FF D8 and
     *       reads that image, so the walk goes on from there;</li>
     *   <li>anything libjpeg rejects (no SOI, a second SOI, a length under 2) ends it.</li>
     * </ul>
     */
    static final class JpegSniffer {
        private enum State { START, SOI_FF, SOI_D8, SEEK_FF, MARKER, LENGTH_HI, LENGTH_LO, FRAME, SKIP, NEXT_FF, NEXT_D8, DONE }

        private State state = State.START;
        private boolean frameSegment;
        private int length;
        private long skip;
        private final int[] frame = new int[6];
        private int frameBytes;

        boolean done() {
            return state == State.DONE;
        }

        /** Takes bytes from {@code b[off, off+len)}; returns how many it used (at least one, unless done or len is 0). */
        int feed(byte[] b, int off, int len) {
            if (len <= 0 || state == State.DONE) return 0;
            if (state == State.SKIP) {
                int n = (int) Math.min(skip, len);
                skip -= n;
                if (skip == 0) state = State.SEEK_FF;
                return n;
            }
            step(b[off] & 0xFF);
            return 1;
        }

        /** {@link #feed} for one byte. */
        void feedByte(int c) {
            if (state == State.DONE) return;
            if (state == State.SKIP) {
                if (--skip == 0) state = State.SEEK_FF;
                return;
            }
            step(c);
        }

        private void step(int c) {
            switch (state) {
                case START -> {
                    if (c == 0x0A) state = State.SOI_FF;
                    else soiFf(c);
                }
                case SOI_FF -> soiFf(c);
                case SOI_D8 -> state = c == 0xD8 ? State.SEEK_FF : State.DONE;
                case SEEK_FF -> {
                    if (c == 0xFF) state = State.MARKER;
                }
                case MARKER -> marker(c);
                case LENGTH_HI -> {
                    length = c << 8;
                    state = State.LENGTH_LO;
                }
                case LENGTH_LO -> {
                    length |= c;
                    if (length < 2) {
                        state = State.DONE;
                    } else if (frameSegment) {
                        frameBytes = 0;
                        state = State.FRAME;
                    } else {
                        skipThen(length - 2);
                    }
                }
                case FRAME -> {
                    frame[frameBytes++] = c;
                    if (frameBytes == frame.length) {
                        long height = (frame[1] << 8) | frame[2];
                        long width = (frame[3] << 8) | frame[4];
                        long components = frame[5];
                        if (height * width * components > MAX_JPEG_SAMPLES) throw AiFormatException.badFile(TOO_MUCH_DATA);
                        skipThen(length - 2L - frame.length);
                    }
                }
                case NEXT_FF -> {
                    if (c == 0xFF) state = State.NEXT_D8;
                }
                case NEXT_D8 -> {
                    if (c == 0xD8) state = State.SEEK_FF;
                    else if (c != 0xFF) state = State.NEXT_FF;
                }
                default -> {
                }
            }
        }

        private void soiFf(int c) {
            state = c == 0xFF ? State.SOI_D8 : State.DONE;
        }

        private void marker(int c) {
            if (c == 0xFF) return; // fill
            if (c == 0x00) {
                state = State.SEEK_FF;
            } else if ((c >= 0xD0 && c <= 0xD7) || c == 0x01) {
                state = State.SEEK_FF; // RSTn, TEM: no length
            } else if (c == 0xD8 || c == 0xDA) {
                state = State.DONE; // a second SOI is an error; SOS: the frame is known
            } else if (c == 0xD9) {
                state = State.NEXT_FF; // tables-only: the reader reads the next image
            } else {
                frameSegment = c >= 0xC0 && c <= 0xCF && c != 0xC4 && c != 0xC8 && c != 0xCC;
                state = State.LENGTH_HI;
            }
        }

        private void skipThen(long n) {
            if (n <= 0) {
                state = State.SEEK_FF;
            } else {
                skip = n;
                state = State.SKIP;
            }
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
