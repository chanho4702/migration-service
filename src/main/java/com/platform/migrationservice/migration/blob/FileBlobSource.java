package com.platform.migrationservice.migration.blob;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 로컬 파일(스풀·마운트 경로) — 임의 오프셋부터 다시 읽을 수 있다. */
public record FileBlobSource(Path path) implements BlobSource {

    @Override
    public InputStream open(long offset) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        channel.position(offset);
        return Channels.newInputStream(channel);
    }

    @Override
    public boolean repeatable() {
        return true;
    }

    @Override
    public Long size() {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return null;
        }
    }
}
