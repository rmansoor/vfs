package com.google.cloud.storage;

/** Makes a {@link Blob} without a server. Lives in the SDK's package because the constructor is package-private. */
public final class TestBlobs {
  private TestBlobs() {
  }

  public static Blob blob(Storage storage, String bucket, String name, long size) {
    return new Blob(storage, new BlobInfo.BuilderImpl(BlobInfo.newBuilder(bucket, name).setSize(size).build()));
  }
}
