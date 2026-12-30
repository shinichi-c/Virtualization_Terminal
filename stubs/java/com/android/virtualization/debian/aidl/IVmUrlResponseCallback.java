package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
public interface IVmUrlResponseCallback extends IInterface {
    void onUrlHandled(boolean handled) throws RemoteException;
    abstract class Stub extends Binder implements IVmUrlResponseCallback {
        @Override public IBinder asBinder() { return this; }
    }
}
