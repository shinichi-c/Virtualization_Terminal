package com.android.virtualization.terminal;
import java.nio.ByteBuffer;
public final class FileInfoList {
    public static FileInfoList getRootAsFileInfoList(ByteBuffer bb) { return new FileInfoList(); }
    public int entriesLength() { return 0; }
    public FileInfo entries(int i) { return new FileInfo(); }
}
