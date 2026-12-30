package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
public interface IVmUrlCallback extends IInterface {
    void openUrl(String url, IVmUrlResponseCallback responseCallback) throws RemoteException;
    abstract class Stub extends Binder implements IVmUrlCallback {
        @Override public IBinder asBinder() { return this; }
    }
}
