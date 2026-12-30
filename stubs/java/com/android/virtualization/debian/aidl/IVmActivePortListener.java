package com.android.virtualization.debian.aidl;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
import java.util.List;
public interface IVmActivePortListener extends IInterface {
    class ActivePort {
        public int port;
        public String comm = "";
    }
    void reportActivePorts(List<ActivePort> ports) throws RemoteException;
    abstract class Stub extends Binder implements IVmActivePortListener {
        @Override public IBinder asBinder() { return this; }
    }
}
