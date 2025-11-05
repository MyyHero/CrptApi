package dev.testtask;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class CrptApi {

    private final String baseUrl;
    private final String bearerToken;
    private final HttpClient http;
    private final long windowMillis;
    private final int requestLimit;

    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition permitAvailable = lock.newCondition();
    private final Deque<Long> timestamps = new ArrayDeque<>();


    public CrptApi(TimeUnit timeUnit, int requestLimit, String bearerToken) {
        this("https://ismp.crpt.ru", timeUnit, requestLimit, bearerToken);
    }

    public CrptApi(String baseUrl, TimeUnit timeUnit, int requestLimit, String bearerToken) {
        if (requestLimit <= 0) throw new IllegalArgumentException("requestLimit must be > 0");
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.bearerToken = Objects.requireNonNull(bearerToken, "bearerToken");
        this.windowMillis = timeUnit.toMillis(1);
        this.requestLimit = requestLimit;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }


    public String createRussianProductionIntroduceDocument(String productGroup,
                                                           IntroduceGoodsDocument document,
                                                           String signatureB64) throws IOException, InterruptedException {
        Objects.requireNonNull(productGroup, "productGroup");
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(signatureB64, "signatureB64");
        return createViaUnifiedEndpoint(productGroup, document, signatureB64, "LP_INTRODUCE_GOODS", "MANUAL");
    }

    public String createViaUnifiedEndpoint(String productGroup,
                                           Object documentObject,
                                           String signatureB64,
                                           String type,
                                           String documentFormat /* MANUAL|XML|CSV */)
            throws IOException, InterruptedException {

        acquirePermit();


        String docJson = Json.minify(documentObject);
        String docBase64 = Base64.getEncoder().encodeToString(docJson.getBytes(StandardCharsets.UTF_8));

        UnifiedCreateRequest body = new UnifiedCreateRequest(documentFormat, docBase64, signatureB64, type);
        String bodyJson = Json.minify(body);

        String url = baseUrl.endsWith("/")
                ? baseUrl + "api/v3/lk/documents/create?pg=" + urlEncode(productGroup)
                : baseUrl + "/api/v3/lk/documents/create?pg=" + urlEncode(productGroup);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .header("Accept", "*/*")
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String responseBody = resp.body();

        if (resp.statusCode() / 100 != 2) {
            throw new IOException("CRPT error " + resp.statusCode() + ": " + responseBody);
        }

        String id = Json.tryExtractStringField(responseBody, "value");
        if (id != null) return id;

        id = Json.tryExtractStringField(responseBody, "id");
        return (id != null) ? id : responseBody;
    }


    private void acquirePermit() throws InterruptedException {
        lock.lock();
        try {
            for (;;) {
                long now = System.currentTimeMillis();
                while (!timestamps.isEmpty() && (now - timestamps.peekFirst() >= windowMillis)) {
                    timestamps.pollFirst();
                }
                if (timestamps.size() < requestLimit) {
                    timestamps.addLast(now);
                    return;
                }
                long oldest = timestamps.peekFirst();
                long waitMillis = (oldest + windowMillis) - now;
                if (waitMillis <= 0) continue;
                permitAvailable.await(waitMillis, TimeUnit.MILLISECONDS);
            }
        } finally {
            permitAvailable.signalAll();
            lock.unlock();
        }
    }


    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }


    public static final class IntroduceGoodsDocument {
        public Description description;
        public String doc_id;
        public String doc_status;
        public String doc_type;
        public Boolean importRequest;
        public String owner_inn;
        public String participant_inn;
        public String producer_inn;
        public String production_date;
        public String production_type;
        public List<Product> products = new ArrayList<>();
        public String reg_date;
        public String reg_number;

        public static final class Description {
            public String participantInn;
        }

        public static final class Product {
            public String certificate_document;
            public String certificate_document_date;     // "yyyy-MM-dd"
            public String certificate_document_number;
            public String owner_inn;
            public String producer_inn;
            public String production_date;               // "yyyy-MM-dd"
            public String tnved_code;
            public String uit_code;
            public String uitu_code;
        }
    }


    private static final class UnifiedCreateRequest {
        public String document_format;     // "MANUAL" | "XML" | "CSV"
        public String product_document;    // Base64(JSON.stringify(document))
        public String signature;           // откреплённая подпись в Base64
        public String type;                // напр. "LP_INTRODUCE_GOODS"

        UnifiedCreateRequest(String document_format, String product_document, String signature, String type) {
            this.document_format = document_format;
            this.product_document = product_document;
            this.signature = signature;
            this.type = type;
        }
    }


    private static final class Json {

        static String minify(Object obj) {
            StringBuilder sb = new StringBuilder(256);
            writeValue(sb, obj);
            return sb.toString();
        }

        static String tryExtractStringField(String json, String field) {
            String needle = "\"" + field + "\"";
            int i = json.indexOf(needle);
            if (i < 0) return null;
            i = json.indexOf(':', i + needle.length());
            if (i < 0) return null;
            // пропустим пробелы
            while (i + 1 < json.length() && Character.isWhitespace(json.charAt(i + 1))) i++;
            if (i + 1 >= json.length() || json.charAt(i + 1) != '"') return null;
            int start = i + 2;
            int end = start;
            while (end < json.length()) {
                char c = json.charAt(end);
                if (c == '\\') { end += 2; continue; }
                if (c == '"') break;
                end++;
            }
            if (end >= json.length()) return null;
            return json.substring(start, end);
        }

        private static void writeValue(StringBuilder sb, Object v) {
            if (v == null) { sb.append("null"); return; }
            if (v instanceof String) { writeString(sb, (String) v); return; }
            if (v instanceof Number || v instanceof Boolean) { sb.append(v.toString()); return; }
            if (v instanceof List) {
                @SuppressWarnings("unchecked") List<Object> list = (List<Object>) v;
                sb.append('[');
                boolean first = true;
                for (Object o : list) {
                    if (!first) sb.append(',');
                    writeValue(sb, o);
                    first = false;
                }
                sb.append(']');
                return;
            }
            sb.append('{');
            var fields = v.getClass().getFields();
            boolean first = true;
            for (var f : fields) {
                try {
                    Object fv = f.get(v);
                    if (fv == null) continue;
                    if (!first) sb.append(',');
                    writeString(sb, f.getName());
                    sb.append(':');
                    writeValue(sb, fv);
                    first = false;
                } catch (IllegalAccessException ignored) { }
            }
            sb.append('}');
        }

        private static void writeString(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' : sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            sb.append('"');
        }
    }
}
