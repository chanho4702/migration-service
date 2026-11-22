package com.platform.migrationservice.migration.notion.api;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * 노션 호스팅 파일을 스트림으로 연다 — 바이트를 힙·디스크에 모으지 않는다(엔진 blob 전송기가 그대로
 * 위키 업로드 세션으로 흘린다).
 *
 * <ul>
 *   <li>열 때마다 {@link NotionFileSourceResolver}로 URL을 새로 받는다. 만료 1분 전이거나 서명 URL이
 *       403/400(만료·서명 오류)을 주면 <b>한 번</b> 다시 조회해 재시도한다(AC-8.1 "만료 URL 회복").</li>
 *   <li>URL은 응답이 준 값이라 규칙의 예외다 — https만, 설정된 호스트 접미사만, 리다이렉트 금지.</li>
 *   <li>외부 URL 파일은 받지 않는다 — {@link NotionApiException.Kind#REJECTED}(code {@code external_file}).
 *       호출자는 링크로 남긴다.</li>
 *   <li>{@code offset > 0}이면 {@code Range}로 이어 받는다(206 필수). 원본이 Range를 무시하면(200)
 *       처음부터 읽으며 건너뛴다(기획 R-04).</li>
 *   <li>다운로드 예산은 API 예산과 따로 둔다(기획 §C-5: 서명 URL 20 rps).</li>
 * </ul>
 */
public class NotionFileDownloader {

    private static final Duration EXPIRY_MARGIN = Duration.ofMinutes(1);

    private final NotionFileSourceResolver resolver;
    private final NotionRequestBudget downloadBudget;
    private final List<String> allowedHostSuffixes;
    private final Duration timeout;
    private final HttpClient http;
    private final Clock clock;

    public NotionFileDownloader(NotionFileSourceResolver resolver, NotionRequestBudget downloadBudget,
                                List<String> allowedHostSuffixes, Duration timeout, Clock clock) {
        this.resolver = resolver;
        this.downloadBudget = downloadBudget;
        this.allowedHostSuffixes = List.copyOf(allowedHostSuffixes);
        this.timeout = timeout;
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build();
    }

    /** 열린 파일 — 바이트 스트림과 원본이 알려 준 크기·이름. */
    public record OpenedFile(InputStream body, long contentLength, String name, boolean resumed) {
    }

    public OpenedFile open(NotionFileLocator locator, long offset) {
        NotionFileSourceResolver.NotionFileSource source = resolver.resolve(locator);
        if (source.expiresAt() != null && source.expiresAt().minus(EXPIRY_MARGIN).isBefore(clock.instant())) {
            source = resolver.resolve(locator);
        }
        try {
            return fetch(source, offset);
        } catch (ExpiredUrl expired) {
            // 받는 사이 만료됐다 — 위치로 다시 조회해 새 URL로 한 번 더(만료 후 locator 재조회로 재개).
            try {
                return fetch(resolver.resolve(locator), offset);
            } catch (ExpiredUrl again) {
                throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, again.status, "file_url_expired",
                        null, "file url still rejected after refresh", null);
            }
        }
    }

    private OpenedFile fetch(NotionFileSourceResolver.NotionFileSource source, long offset) throws ExpiredUrl {
        if (source.external()) {
            throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "external_file", null,
                    "external file is linked, not copied", null);
        }
        URI uri = allowedUri(source.url());
        try {
            downloadBudget.acquire();
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(timeout).GET();
            if (offset > 0) {
                request.header("Range", "bytes=" + offset + "-");
            }
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status == 200 || status == 206) {
                downloadBudget.onSuccess();
                InputStream body = response.body();
                boolean resumed = status == 206;
                if (offset > 0 && !resumed) {
                    skipFully(body, offset);
                }
                long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
                long total = length < 0 ? -1 : (resumed ? offset + length : length);
                return new OpenedFile(body, total, source.name(), resumed);
            }
            response.body().close();
            if (status == 403 || status == 400 || status == 410) {
                throw new ExpiredUrl(status);
            }
            if (status == 429 || status == 503) {
                Duration retry = response.headers().firstValue("Retry-After")
                        .map(NotionFileDownloader::seconds).orElse(Duration.ofSeconds(30));
                downloadBudget.onThrottled(retry);
                throw new NotionApiException(NotionApiException.Kind.THROTTLED, status, null, retry,
                        "file download throttled", null);
            }
            NotionApiException.Kind kind = status == 404 ? NotionApiException.Kind.NOT_FOUND
                    : status >= 500 ? NotionApiException.Kind.UNAVAILABLE : NotionApiException.Kind.REJECTED;
            throw new NotionApiException(kind, status, null, null, "file download status " + status, null);
        } catch (IOException exception) {
            throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, 0, null, null, "file download io", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, 0, null, null, "interrupted", exception);
        }
    }

    /** https + 허용 호스트 접미사만. 테스트의 가짜 서버는 접미사로 {@code 127.0.0.1}을 명시해 연다. */
    private URI allowedUri(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException exception) {
            throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "bad_file_url", null, "bad file url", null);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopbackTest = "http".equals(scheme) && allowedHostSuffixes.contains(host)
                && ("127.0.0.1".equals(host) || "localhost".equals(host));
        if (!"https".equals(scheme) && !loopbackTest) {
            throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "file_url_not_https", null,
                    "file url must be https", null);
        }
        boolean allowed = allowedHostSuffixes.stream()
                .map(suffix -> suffix.toLowerCase(Locale.ROOT))
                .anyMatch(suffix -> host.equals(suffix) || (suffix.startsWith(".") && host.endsWith(suffix)));
        if (!allowed || uri.getUserInfo() != null) {
            throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "file_host_not_allowed", null,
                    "file host is not allowed", null);
        }
        return uri;
    }

    private static void skipFully(InputStream body, long offset) throws IOException {
        long remaining = offset;
        byte[] scratch = new byte[64 * 1024];
        while (remaining > 0) {
            int read = body.read(scratch, 0, (int) Math.min(scratch.length, remaining));
            if (read < 0) {
                throw new IOException("file shorter than resume offset");
            }
            remaining -= read;
        }
    }

    private static Duration seconds(String raw) {
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(raw.trim())));
        } catch (NumberFormatException exception) {
            return Duration.ofSeconds(30);
        }
    }

    private static final class ExpiredUrl extends Exception {
        private final int status;

        private ExpiredUrl(int status) {
            super(null, null, false, false);
            this.status = status;
        }
    }

    /** 만료 판정용 시계(테스트). */
    public static Clock systemClock() {
        return Clock.systemUTC();
    }
}
