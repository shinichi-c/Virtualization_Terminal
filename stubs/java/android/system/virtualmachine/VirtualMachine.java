package android.system.virtualmachine;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.os.ParcelFileDescriptor;
import android.view.MotionEvent;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class VirtualMachine {
    public static final int STATUS_STOPPED = 0;
    public static final int STATUS_RUNNING = 1;
    public static final int STATUS_DELETED = 2;

    /** Implemented by VmController to back original VirtualMachine APIs with LXC. */
    public interface Backend {
        int getStatus();
        void stop() throws IOException;
        ParcelFileDescriptor connectVsock(long port) throws IOException;
        InputStream getConsoleOutput() throws IOException;
        OutputStream getConsoleInput() throws IOException;
        InputStream getLogOutput() throws IOException;
        void shareDirectory(String hostPath) throws IOException;
        void unshareDirectory(String hostPath) throws IOException;
        void attachUsbDevice(UsbDeviceConnection connection) throws IOException;
        void detachUsbDevice(UsbDevice device) throws IOException;
    }

    private final String name;
    private final int cid;
    private final VirtualMachineConfig config;
    private final Backend backend;

    public VirtualMachine() {
        this("ubuntu", 3, new VirtualMachineConfig(), null);
    }

    public VirtualMachine(String name, int cid, VirtualMachineConfig config, Backend backend) {
        this.name = name;
        this.cid = cid;
        this.config = config != null ? config : new VirtualMachineConfig();
        this.backend = backend;
    }

    public String getName() { return name; }
    public int getCid() { return cid; }
    public VirtualMachineConfig getConfig() { return config; }

    public int getStatus() {
        return backend != null ? backend.getStatus() : STATUS_STOPPED;
    }

    public void stop() throws IOException {
        if (backend != null) backend.stop();
    }

    public InputStream getConsoleOutput() throws IOException {
        return backend != null ? backend.getConsoleOutput() : new ByteArrayInputStream(new byte[0]);
    }

    public OutputStream getConsoleInput() throws IOException {
        return backend != null ? backend.getConsoleInput() : null;
    }

    public InputStream getLogOutput() throws IOException {
        return backend != null ? backend.getLogOutput() : new ByteArrayInputStream(new byte[0]);
    }

    public void shareDirectory(String hostPath) throws IOException {
        if (backend == null) throw new IOException("No LXC backend");
        backend.shareDirectory(hostPath);
    }

    public void unshareDirectory(String hostPath) throws IOException {
        if (backend == null) throw new IOException("No LXC backend");
        backend.unshareDirectory(hostPath);
    }

    public void attachUsbDevice(UsbDeviceConnection connection) throws IOException {
        if (backend == null) throw new IOException("No LXC backend");
        backend.attachUsbDevice(connection);
    }

    public void detachUsbDevice(UsbDevice device) throws IOException {
        if (backend == null) throw new IOException("No LXC backend");
        backend.detachUsbDevice(device);
    }

    public void setTouchScale(float s) {}
    public boolean sendMultiTouchEvent(MotionEvent e) { return false; }
    public boolean sendTrackpadEvent(MotionEvent e) { return false; }
    public boolean sendMouseEvent(MotionEvent e) { return false; }
    public boolean sendKeyEvent(short scanCode, boolean down) { return false; }
    public void sendTabletModeEvent(boolean tabletMode) {}

    public ParcelFileDescriptor connectVsock(long port) throws IOException {
        if (backend == null) throw new IOException("No LXC backend");
        return backend.connectVsock(port);
    }
}
