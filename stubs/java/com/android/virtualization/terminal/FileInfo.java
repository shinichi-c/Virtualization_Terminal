package com.android.virtualization.terminal;
import java.nio.ByteBuffer;
public final class FileInfo {
    public static FileInfo getRootAsFileInfo(ByteBuffer bb) { return new FileInfo(); }
    public String name() { return ""; }
    public long size() { return 0L; }
    public boolean isDir() { return false; }
    public long lastModified() { return 0L; }
}
