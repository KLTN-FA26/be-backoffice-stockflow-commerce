package com.stockflow.chat.internal.domain;

/** Which side of an internal question a person lists: the ones asked of them, the ones they asked, or both. */
public enum InternalRequestSide {
    /** Asked of the caller. */
    ASSIGNED,
    /** Asked by the caller. */
    ASKED,
    /** Asked of the caller or by them. */
    ALL
}
