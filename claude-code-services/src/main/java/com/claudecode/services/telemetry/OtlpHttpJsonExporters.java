package com.claudecode.services.telemetry;

import com.claudecode.http.SharedHttpClient;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OTLP HTTP/JSON exporters ({@code OTEL_EXPORTER_OTLP_PROTOCOL=http/json}) backed by OkHttp and
 * {@link OtlpJsonSerializer}, supporting gzip compression and dynamic {@code otelHeadersHelper}
 * header refresh.
 */
final class OtlpHttpJsonExporters {

    private static final Logger log = LoggerFactory.getLogger(OtlpHttpJsonExporters.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private OtlpHttpJsonExporters() {}

    static LogRecordExporter logs(
            OtelTelemetryConfig.SignalOtlpConfig config, Supplier<Map<String, String>> headersSupplier) {
        HttpJsonSender sender = new HttpJsonSender("logs", config, headersSupplier);
        return new LogRecordExporter() {
            @Override
            public CompletableResultCode export(Collection<LogRecordData> logs) {
                if (logs == null || logs.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeLogs(logs));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    static MetricExporter metrics(
            OtelTelemetryConfig.SignalOtlpConfig config,
            Supplier<Map<String, String>> headersSupplier,
            AggregationTemporalitySelector temporalitySelector) {
        HttpJsonSender sender = new HttpJsonSender("metrics", config, headersSupplier);
        AggregationTemporalitySelector selector = temporalitySelector != null
            ? temporalitySelector
            : AggregationTemporalitySelector.deltaPreferred();
        return new MetricExporter() {
            @Override
            public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
                return selector.getAggregationTemporality(instrumentType);
            }

            @Override
            public CompletableResultCode export(Collection<MetricData> metrics) {
                if (metrics == null || metrics.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeMetrics(metrics));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    static SpanExporter traces(
            OtelTelemetryConfig.SignalOtlpConfig config, Supplier<Map<String, String>> headersSupplier) {
        HttpJsonSender sender = new HttpJsonSender("traces", config, headersSupplier);
        return new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                if (spans == null || spans.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeTraces(spans));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    @FunctionalInterface
    private interface PayloadSupplier {
        String get() throws IOException;
    }

    private static final class HttpJsonSender {
        private final String signal;
        private final String endpoint;
        private final boolean gzip;
        private final Supplier<Map<String, String>> headersSupplier;
        private final OkHttpClient client;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean firstExportLogged = new AtomicBoolean(false);

        private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN (RSA )?PRIVATE KEY-----([^-]+)-----END (?:RSA )?PRIVATE KEY-----");

        private HttpJsonSender(
                String signal,
                OtelTelemetryConfig.SignalOtlpConfig config,
                Supplier<Map<String, String>> headersSupplier) {
            this.signal = signal;
            this.endpoint = config.endpoint();
            this.gzip = Strings.CI.equals("gzip", config.compression());
            this.headersSupplier = headersSupplier;
            Duration timeout = Duration.ofMillis(Math.max(1_000L, config.timeoutMs()));
            OkHttpClient.Builder clientBuilder = SharedHttpClient.shared().newBuilder()
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .writeTimeout(timeout)
                .callTimeout(timeout);
            applyTlsIfConfigured(clientBuilder, config);
            this.client = clientBuilder.build();
        }

        private static void applyTlsIfConfigured(
                OkHttpClient.Builder clientBuilder, OtelTelemetryConfig.SignalOtlpConfig config) {
            Path trustedCertPath = config.trustedCertPath();
            Path clientCertPath = config.clientCertPath();
            Path clientKeyPath = config.clientKeyPath();
            boolean hasTrusted = trustedCertPath != null && Files.isRegularFile(trustedCertPath);
            boolean hasMtls = clientCertPath != null && clientKeyPath != null
                && Files.isRegularFile(clientCertPath) && Files.isRegularFile(clientKeyPath);
            if (!hasTrusted && !hasMtls) {
                return;
            }
            try {
                X509TrustManager trustManager = hasTrusted
                    ? loadTrustManager(Files.readAllBytes(trustedCertPath))
                    : loadDefaultTrustManager();
                KeyManager[] keyManagers = hasMtls
                    ? loadKeyManagers(Files.readAllBytes(clientCertPath), Files.readAllBytes(clientKeyPath))
                    : null;
                SSLContext sslContext = SSLContext.getInstance("TLS");
                sslContext.init(keyManagers, new TrustManager[]{trustManager}, null);
                clientBuilder.sslSocketFactory(sslContext.getSocketFactory(), trustManager);
            } catch (Exception e) {
                log.warn("[3P telemetry] Failed configuring OTLP http/json TLS: {}", e.getMessage());
            }
        }

        private static X509TrustManager loadDefaultTrustManager() throws GeneralSecurityException {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            return extractX509TrustManager(tmf);
        }

        private static X509TrustManager loadTrustManager(byte[] pemBytes)
                throws GeneralSecurityException, IOException {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(pemBytes));
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            int idx = 0;
            for (Certificate cert : certs) {
                trustStore.setCertificateEntry("otel-ca-" + idx++, cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trustStore);
            return extractX509TrustManager(tmf);
        }

        private static X509TrustManager extractX509TrustManager(TrustManagerFactory tmf)
                throws GeneralSecurityException {
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    return x509;
                }
            }
            throw new GeneralSecurityException("No X509TrustManager available");
        }

        private static KeyManager[] loadKeyManagers(byte[] certPemBytes, byte[] keyPemBytes)
                throws GeneralSecurityException, IOException {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(certPemBytes));
            Certificate[] chain = certs.toArray(new Certificate[0]);
            PrivateKey privateKey = parsePrivateKeyPem(new String(keyPemBytes, StandardCharsets.UTF_8));
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            char[] password = new char[0];
            keyStore.load(null, password);
            keyStore.setKeyEntry("otel-client", privateKey, password, chain);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, password);
            return kmf.getKeyManagers();
        }

        private static PrivateKey parsePrivateKeyPem(String pem) throws GeneralSecurityException {
            Matcher matcher = PEM_PRIVATE_KEY.matcher(pem);
            if (!matcher.find()) {
                throw new GeneralSecurityException("Unsupported or missing PEM private key block");
            }
            boolean isPkcs1Rsa = matcher.group(1) != null;
            String base64Body = matcher.group(2).replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(base64Body);
            if (isPkcs1Rsa) {
                der = wrapPkcs1RsaInPkcs8(der);
            }
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            for (String alg : List.of("RSA", "EC", "Ed25519")) {
                try {
                    return KeyFactory.getInstance(alg).generatePrivate(spec);
                } catch (GeneralSecurityException _) {
                    // Try next key algorithm.
                }
            }
            throw new GeneralSecurityException("Unable to decode private key with RSA, EC, or Ed25519");
        }

        private static byte[] wrapPkcs1RsaInPkcs8(byte[] pkcs1Bytes) {
            byte[] rsaAlgId = new byte[]{
                0x30, 0x0d,
                0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
                0x05, 0x00
            };
            byte[] version = new byte[]{0x02, 0x01, 0x00};
            byte[] octetHeader = derTagAndLength((byte) 0x04, pkcs1Bytes.length);
            int innerLen = version.length + rsaAlgId.length + octetHeader.length + pkcs1Bytes.length;
            byte[] seqHeader = derTagAndLength((byte) 0x30, innerLen);
            byte[] out = new byte[seqHeader.length + innerLen];
            int pos = 0;
            System.arraycopy(seqHeader, 0, out, pos, seqHeader.length);
            pos += seqHeader.length;
            System.arraycopy(version, 0, out, pos, version.length);
            pos += version.length;
            System.arraycopy(rsaAlgId, 0, out, pos, rsaAlgId.length);
            pos += rsaAlgId.length;
            System.arraycopy(octetHeader, 0, out, pos, octetHeader.length);
            pos += octetHeader.length;
            System.arraycopy(pkcs1Bytes, 0, out, pos, pkcs1Bytes.length);
            return out;
        }

        private static byte[] derTagAndLength(byte tag, int length) {
            if (length < 0x80) {
                return new byte[]{tag, (byte) length};
            }
            if (length < 0x100) {
                return new byte[]{tag, (byte) 0x81, (byte) length};
            }
            return new byte[]{tag, (byte) 0x82, (byte) (length >> 8), (byte) (length & 0xff)};
        }

        CompletableResultCode send(PayloadSupplier payloadSupplier) {
            if (closed.get()) {
                return CompletableResultCode.ofFailure();
            }
            try {
                byte[] payload = payloadSupplier.get().getBytes(StandardCharsets.UTF_8);
                if (gzip) {
                    payload = compressGzip(payload);
                }
                Request.Builder reqBuilder = new Request.Builder()
                    .url(endpoint)
                    .post(RequestBody.create(payload, JSON));
                if (gzip) {
                    reqBuilder.header("Content-Encoding", "gzip");
                }
                Map<String, String> headers = headersSupplier.get();
                if (headers != null) {
                    headers.forEach(reqBuilder::header);
                }
                try (Response response = client.newCall(reqBuilder.build()).execute()) {
                    boolean ok = response.isSuccessful();
                    if (firstExportLogged.compareAndSet(false, true)) {
                        log.debug("[3P telemetry] First {} http/json export: {}",
                            signal, ok ? "SUCCESS" : "FAILED (HTTP " + response.code() + ")");
                    }
                    if (!ok) {
                        log.warn("[3P telemetry] OTLP http/json {} export failed: HTTP {}",
                            signal, response.code());
                    }
                    return ok ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
                }
            } catch (Exception e) {
                if (firstExportLogged.compareAndSet(false, true)) {
                    log.debug("[3P telemetry] First {} http/json export: FAILED ({})",
                        signal, e.getMessage());
                }
                log.warn("[3P telemetry] OTLP http/json {} export failed: {}", signal, e.getMessage());
                return CompletableResultCode.ofFailure();
            }
        }

        void shutdown() {
            closed.set(true);
        }

        private static byte[] compressGzip(byte[] raw) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(raw);
            }
            return out.toByteArray();
        }
    }
}
