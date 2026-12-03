package veil;

/** Optional terminal notice; older clients ignore its unknown opcode and see EOF. */
enum HostDisconnect {
    KICKED("REMOVED BY HOST"),
    SHUTDOWN("HOST SHUT DOWN");

    private final String title;
    HostDisconnect(String title) { this.title=title; }
    String title() { return title; }
    String frame() { return "SESSION_END|1|"+name(); }

    static HostDisconnect read(String frame) {
        for(var reason:values())if(reason.frame().equals(frame))return reason;
        return null;
    }
}
