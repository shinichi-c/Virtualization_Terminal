package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
public interface ISftpServerCallback extends IInterface {
    void onSftpServerStarted(int port) throws RemoteException;
    void onSftpServerFailed(String reason) throws RemoteException;
    abstract class Stub extends Binder implements ISftpServerCallback {
        @Override public IBinder asBinder() { return this; }
    }
}
