package com.xrsearch.storage;

/**
 * 存储健康状态。
 * <p>
 * 只保存“是否降级 + 可操作原因”，把状态文本与判断集中在一处，
 * 避免启动流程、/xrs status 与命令层各自拼字符串导致口径不一致。
 */
public final class StorageHealth {

    private volatile String fallbackReason;

    /** 标记为健康（数据库成功初始化或恢复后调用）。 */
    public void markHealthy() {
        fallbackReason = null;
    }

    /**
     * 标记为降级。
     *
     * @param reason 可操作原因；空值会被归一为“数据库未就绪”
     */
    public void markDegraded(String reason) {
        String text = reason == null ? "" : reason.trim();
        fallbackReason = text.isEmpty() ? "数据库未就绪" : text;
    }

    public boolean isDegraded() {
        return fallbackReason != null;
    }

    public String reason() {
        return fallbackReason;
    }

    /** 状态文本：正常时只显示后端名，降级时附明确原因。 */
    public String status(String storageName) {
        String name = storageName == null ? "未知" : storageName;
        String reason = fallbackReason;
        return reason == null ? name : name + "（已降级：" + reason + "）";
    }
}
