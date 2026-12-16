package io.github.rmansoor.vfs.s3;

import io.github.rmansoor.vfs.testkit.VfsProviderContract.StoreQuirk;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;

/** Wraps the SDK's {@link S3Client} so that the real store (MinIO) shows a quirk the kit asks for. */
final class S3Quirks {

  /** The token of the empty page that comes before the real first page. */
  private static final String EMPTY_PAGE_TOKEN = "kit-empty-first-page";

  private S3Quirks() {
  }

  static S3Client wrap(S3Client real, StoreQuirk quirk, String failureText) {
    return (S3Client) Proxy.newProxyInstance(S3Quirks.class.getClassLoader(), new Class<?>[] {S3Client.class}, (proxy, m, args) -> {
      if (quirk == StoreQuirk.EMPTY_FIRST_PAGES && m.getName().equals("listObjectsV2") && args != null && args.length == 1
          && args[0] instanceof ListObjectsV2Request req) {
        if (req.continuationToken() == null) {
          return ListObjectsV2Response.builder().isTruncated(true).nextContinuationToken(EMPTY_PAGE_TOKEN).keyCount(0).build();
        }
        if (EMPTY_PAGE_TOKEN.equals(req.continuationToken())) {
          return real.listObjectsV2(req.toBuilder().continuationToken(null).build());
        }
      }
      if (quirk == StoreQuirk.READ_FAILS_MID_STREAM && m.getName().equals("getObject") && args != null && args.length == 1
          && args[0] instanceof GetObjectRequest req) {
        ResponseInputStream<GetObjectResponse> in = real.getObject(req);
        return new ResponseInputStream<>(in.response(), AbortableInputStream.create(failingAfterOneByte(in, failureText)));
      }
      return call(real, m, args);
    });
  }

  private static Object call(Object target, Method m, Object[] args) throws Throwable {
    try {
      return m.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static InputStream failingAfterOneByte(InputStream real, String failureText) {
    return new FilterInputStream(real) {
      private boolean gaveOne;

      @Override
      public int read() throws IOException {
        if (!gaveOne) {
          gaveOne = true;
          return super.read();
        }
        throw SdkClientException.create(failureText);
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (!gaveOne && len > 0) {
          int c = read();
          if (c < 0) {
            return -1;
          }
          b[off] = (byte) c;
          return 1;
        }
        throw SdkClientException.create(failureText);
      }
    };
  }
}
