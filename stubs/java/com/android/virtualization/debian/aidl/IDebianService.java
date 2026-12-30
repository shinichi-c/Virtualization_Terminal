package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
import java.util.Collections;
import java.util.List;
public interface IDebianService extends IInterface {
    String DESCRIPTOR = "com.android.virtualization.debian.aidl.IDebianService";
    void setVmActivePortListener(IVmActivePortListener listener) throws RemoteException;
    void setVmUrlCallback(IVmUrlCallback callback) throws RemoteException;
    void requestStorageBalloon(long availableBytes) throws RemoteException;
    void startStreamingLogs(String source, IVmLogCallback callback) throws RemoteException;
    void startSftpServer(String token, ISftpServerCallback callback) throws RemoteException;
    void setFileSystemObserver(IFileSystemObserverCallback observer) throws RemoteException;
    List<SearchFileInfo> querySearchFiles(String rootPath, String query, int limit) throws RemoteException;
    List<RecentFileInfo> queryRecentFiles(String rootPath, int limit) throws RemoteException;
    void updateClipboard(String text) throws RemoteException;
    String readClipboard() throws RemoteException;
    void requestForwarding(int guestTcpPort, int vsockPort) throws RemoteException;
    abstract class Stub extends Binder implements IDebianService {
        public static IDebianService asInterface(IBinder b) { return null; }
        @Override public IBinder asBinder() { return this; }
        @Override public void setVmActivePortListener(IVmActivePortListener l) {}
        @Override public void setVmUrlCallback(IVmUrlCallback c) {}
        @Override public void requestStorageBalloon(long b) {}
        @Override public void startStreamingLogs(String s, IVmLogCallback c) {}
        @Override public void startSftpServer(String t, ISftpServerCallback c) {}
        @Override public void setFileSystemObserver(IFileSystemObserverCallback o) {}
        @Override public List<SearchFileInfo> querySearchFiles(String r, String q, int l) { return Collections.emptyList(); }
        @Override public List<RecentFileInfo> queryRecentFiles(String r, int l) { return Collections.emptyList(); }
        @Override public void updateClipboard(String t) {}
        @Override public String readClipboard() { return ""; }
        @Override public void requestForwarding(int g, int v) {}
    }
}
