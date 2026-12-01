package com.squaretoast.realtime;

/** SSE event names. Only {@link #AVAILABILITY} and {@link #MENU} are public; the others name tables and dishes. */
public final class Topics {

    public static final String AVAILABILITY = "availability";
    public static final String COURSE = "course";
    public static final String ORDER = "order";
    /** K9: the kitchen's load and quote, for staff screens only (never the public stream). */
    public static final String KITCHEN = "kitchen";
    /** Slice 13: a check's payments changed; carries only the check id. */
    public static final String CHECK = "check";
    /** Slice B7: a publish changed this store's menu; carries only the new menu version, so it is public. */
    public static final String MENU = "menu";

    private Topics() {}
}
