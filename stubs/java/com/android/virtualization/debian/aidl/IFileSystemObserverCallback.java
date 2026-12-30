package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
public interface IFileSystemObserverCallback extends IInterface {
    void onFileSystemEvents(String[] parentPaths) throws RemoteException;
    abstract class Stub extends Binder implements IFileSystemObserverCallback {
        @Override public IBinder asBinder() { return this; }
    }
}
