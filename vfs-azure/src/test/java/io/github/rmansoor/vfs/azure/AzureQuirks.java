package io.github.rmansoor.vfs.azure;

import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpPipelineCallContext;
import com.azure.core.http.HttpPipelineNextPolicy;
import com.azure.core.http.HttpPipelinePosition;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.http.HttpResponse;
import io.github.rmansoor.vfs.testkit.VfsProviderContract.StoreQuirk;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** HTTP pipeline policies that make the real store (Azurite) show a quirk the kit asks for. */
final class AzureQuirks {

  private AzureQuirks() {
  }

  /** The marker of the empty first page. Sent back, it leads to the real first page. */
  static final String FIRST_PAGE_MARKER = "kit-empty-first-page";

  /**
   * The policies that make the store show {@code quirk}. For {@link StoreQuirk#READ_FAILS_MID_STREAM} the file must be larger than the
   * stream's first 4 MiB chunk, which it downloads when it is opened: see {@link AzureContractTest#midStreamReadSize()}.
   */
  static List<HttpPipelinePolicy> policies(StoreQuirk quirk, String failureText) {
    return List.of(switch (quirk) {
      case EMPTY_FIRST_PAGES -> emptyFirstPages();
      case READ_FAILS_MID_STREAM -> laterChunksFail(failureText);
    });
  }

  /**
   * A policy that answers the first page of every blob listing with no blobs and the marker
   * {@link #FIRST_PAGE_MARKER}, and a listing from that marker with the real first page.
   */
  static HttpPipelinePolicy emptyFirstPages() {
    return new HttpPipelinePolicy() {
      @Override
      public HttpPipelinePosition getPipelinePosition() {
        return HttpPipelinePosition.PER_CALL;            // before the shared key signs the URL it changes
      }

      @Override
      public Mono<HttpResponse> process(HttpPipelineCallContext context, HttpPipelineNextPolicy next) {
        return emptyFirstPage(context, next);
      }
    };
  }

  /** The empty first page, and the real one behind its marker. */
  private static Mono<HttpResponse> emptyFirstPage(HttpPipelineCallContext context, HttpPipelineNextPolicy next) {
    HttpRequest request = context.getHttpRequest();
    String query = request.getUrl().getQuery();
    if (request.getHttpMethod() != HttpMethod.GET || query == null || !query.contains("comp=list")
        || !query.contains("restype=container")) {
      return next.process();
    }
    String marker = "marker=" + FIRST_PAGE_MARKER;
    if (query.contains(marker)) {                       // the token of the empty page: list from the start
      String rest = java.util.Arrays.stream(query.split("&")).filter(q -> !q.equals(marker))
          .collect(java.util.stream.Collectors.joining("&"));
      request.setUrl(request.getUrl().toString().replace("?" + query, "?" + rest));
      return next.process();
    }
    if (query.matches("(.*&)?marker=.*")) {
      return next.process();                            // a later page
    }
    return next.process().flatMap(response -> response.getBodyAsByteArray().map(body -> {
      String xml = new String(body, StandardCharsets.UTF_8)
          .replaceAll("(?s)<Blobs>.*</Blobs>|<Blobs\\s*/>", "<Blobs />")
          .replaceAll("(?s)<NextMarker>.*</NextMarker>|<NextMarker\\s*/>", "")
          .replace("</EnumerationResults>", "<NextMarker>" + FIRST_PAGE_MARKER + "</NextMarker></EnumerationResults>");
      return withBody(response, xml.getBytes(StandardCharsets.UTF_8));
    }));
  }

  /** {@code real} with another body. */
  private static HttpResponse withBody(HttpResponse real, byte[] body) {
    HttpHeaders headers = new HttpHeaders(real.getHeaders()).set(HttpHeaderName.CONTENT_LENGTH, Integer.toString(body.length));
    return new HttpResponse(real.getRequest()) {
      @Override
      public int getStatusCode() {
        return real.getStatusCode();
      }

      @Override
      @Deprecated
      public String getHeaderValue(String name) {
        return headers.getValue(HttpHeaderName.fromString(name));
      }

      @Override
      public HttpHeaders getHeaders() {
        return headers;
      }

      @Override
      public Flux<ByteBuffer> getBody() {
        return Flux.just(ByteBuffer.wrap(body));
      }

      @Override
      public Mono<byte[]> getBodyAsByteArray() {
        return Mono.just(body);
      }

      @Override
      public Mono<String> getBodyAsString() {
        return Mono.just(new String(body, StandardCharsets.UTF_8));
      }

      @Override
      public Mono<String> getBodyAsString(Charset charset) {
        return Mono.just(new String(body, charset));
      }
    };
  }

  /**
   * A policy that lets the first chunk of a download through and fails every later one after one byte, with a store
   * error whose message is {@code failureText}: a read that breaks part way through a file larger than one chunk.
   */
  static HttpPipelinePolicy laterChunksFail(String failureText) {
    return (context, next) -> next.process().map(response -> {
      String range = context.getHttpRequest().getHeaders().getValue(com.azure.core.http.HttpHeaderName.fromString("x-ms-range"));
      boolean laterChunk = context.getHttpRequest().getHttpMethod() == HttpMethod.GET
          && !isOperation(context.getHttpRequest().getUrl().getQuery()) && response.getStatusCode() / 100 == 2
          && range != null && !range.startsWith("bytes=0-");
      return laterChunk ? failingAfterOneByte(response, failureText) : response;
    });
  }

  /** Whether a query names an operation ({@code comp=}, such as a listing), rather than being a download's (a SAS token's, or none). */
  private static boolean isOperation(String query) {
    return query != null && java.util.Arrays.stream(query.split("&")).anyMatch(q -> q.startsWith("comp=") || q.startsWith("restype="));
  }

  /** The response with its body cut after one byte and ended by a failure whose message is {@code failureText}. */
  private static HttpResponse failingAfterOneByte(HttpResponse real, String failureText) {
    return new HttpResponse(real.getRequest()) {
      @Override
      public int getStatusCode() {
        return real.getStatusCode();
      }

      @Override
      @Deprecated
      public String getHeaderValue(String name) {
        return real.getHeaderValue(name);
      }

      @Override
      public HttpHeaders getHeaders() {
        return real.getHeaders();
      }

      @Override
      public Flux<ByteBuffer> getBody() {
        return real.getBody().take(1).map(b -> ByteBuffer.wrap(new byte[] {b.hasRemaining() ? b.get() : 0}))
            .concatWith(Flux.error(new IllegalStateException(failureText)));
      }

      @Override
      public Mono<byte[]> getBodyAsByteArray() {
        return Mono.error(new IllegalStateException(failureText));
      }

      @Override
      public Mono<String> getBodyAsString() {
        return Mono.error(new IllegalStateException(failureText));
      }

      @Override
      public Mono<String> getBodyAsString(Charset charset) {
        return Mono.error(new IllegalStateException(failureText));
      }
    };
  }
}
