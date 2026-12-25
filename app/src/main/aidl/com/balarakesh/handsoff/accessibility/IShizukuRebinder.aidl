package com.balarakesh.handsoff.accessibility;

interface IShizukuRebinder {
    void destroy() = 16777114;
    boolean rebindAccessibilityService(String withoutSelf, String withSelf) = 1;
}
