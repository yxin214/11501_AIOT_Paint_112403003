package com.aiot.paint.server;

/**
 * 一位在線使用者的資料（不可變）：userId、名稱、筆跡顏色、IP:Port。
 */
public final class UserInfo {

    public final String userId;
    public final String name;
    public final int color;
    public final String address;

    public UserInfo(String userId, String name, int color, String address) {
        this.userId = userId;
        this.name = name;
        this.color = color;
        this.address = address;
    }
}
