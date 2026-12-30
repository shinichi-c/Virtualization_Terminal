package com.android.system.virtualmachine.flags;

public final class Flags {
    public static boolean terminalUsbSupport() { return true; }
    public static boolean guestFileSharing() { return true; }
    public static boolean selectiveHostFileSharing() { return true; }
    public static boolean vhostUserNetwork() { return false; }
}
