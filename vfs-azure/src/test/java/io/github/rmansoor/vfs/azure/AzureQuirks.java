package io.github.rmansoor.vfs.azure;

import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.http.HttpResponse;
import io.github.rmansoor.vfs.testkit.VfsProviderContract.StoreQuirk;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Optional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** HTTP pipeline policies that make the real store (Azurite) show a quirk the kit asks for. */
final class AzureQuirks {

  private AzureQuirks() {
  }

  /**
   * The policies for {@code quirk}, or empty when this test cannot make it. Neither is made for the kit: Azure's stream
   * downloads its first 4 MiB when it is opened, so the kit's small file never fails part way through.
   */
  static Optional<List<HttpPipelinePolicy>> policies(StoreQuirk quirk, String failureText) {
    return Optional.empty();
  }

  /**
   * A policy that lets the first chunk of a download through and fails every later one after one byte, with a store
   * error whose message is {@code failureText}: a read that breaks part way through a file larger than one chunk.
   */
  static HttpPipelinePolicy laterChunksFail(String failureText) {
    return (context, next) -> next.process().map(response -> {
      String range = context.getHttpRequest().getHeaders().getValue(com.azure.core.http.HttpHeaderName.fromString("x-ms-range"));
      boolean laterChunk = context.getHttpRequest().getHttpMethod() == HttpMethod.GET
          && context.getHttpRequest().getUrl().getQuery() == null && response.getStatusCode() / 100 == 2
          && range != null && !range.startsWith("bytes=0-");
      return laterChunk ? failingAfterOneByte(response, failureText) : response;
    });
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
