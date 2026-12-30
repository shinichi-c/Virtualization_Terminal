package android.system.virtualizationcommon;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
public interface IGuestAgent extends IInterface {
    void shutdownAsync() throws RemoteException;
    IBinder getAgentExtension(String name) throws RemoteException;
    abstract class Stub extends Binder implements IGuestAgent {
        public static IGuestAgent asInterface(IBinder b) { return null; }
        @Override public IBinder asBinder() { return this; }
        @Override public void shutdownAsync() throws RemoteException {}
        @Override public IBinder getAgentExtension(String name) throws RemoteException { return null; }
    }
}
