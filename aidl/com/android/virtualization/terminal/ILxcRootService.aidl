package com.android.virtualization.terminal;

interface ILxcRootService {
    String getState(String name, String lxcPath, String nativeLibDir);
    int startContainer(String name, String lxcPath, String configPath, String logPath, String nativeLibDir);
    int stopContainer(String name, String lxcPath, String nativeLibDir, boolean kill);
    int extractRootfs(String archivePath, String rootfsDir);
    int removeDir(String path);
    int mkdirs(String path, String mode);
    int writeTextFile(String path, String content);
    int execShell(String command);

    // Extensions for original TerminalApp features
    int execArgs(in String[] args);
    String readTextFile(String path);
    boolean fileExists(String path);
    long getDirSizeBytes(String path);
    int bindMount(String source, String target);
    int unmountPath(String target);
    int attachUsbNode(String name, String lxcPath, String nativeLibDir, String rootfsDir, String devicePath);
    int detachUsbNode(String name, String lxcPath, String rootfsDir, String devicePath);
    int extractExt4ToDir(String imagePath, String rootfsDir);
}
