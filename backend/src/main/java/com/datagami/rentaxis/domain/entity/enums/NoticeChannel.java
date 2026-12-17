package com.datagami.rentaxis.domain.entity.enums;

/** How the tenant told the landlord they are leaving (vacating SOP, step 1). */
public enum NoticeChannel {
    /** A reply to the landlord's renewal notice. */
    RENEWAL_NOTICE,
    /** A move-out request application. */
    APPLICATION,
    /** By phone; staff record it in the system. */
    PHONE,
    /** By e-mail. */
    EMAIL
}
