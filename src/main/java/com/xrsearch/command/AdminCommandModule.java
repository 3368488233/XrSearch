package com.xrsearch.command;

import com.xrsearch.XrSearch;
import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.Messages;
import com.xrsearch.loot.LootEntry;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.hook.ItemsAdderHook;
import com.xrsearch.util.BackupUtil;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.hook.PlaceholderHook;
import com.xrsearch.hook.WorldGuardHook;
import com.xrsearch.web.WebEditorServer;

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
class AdminCommandModule extends CommandModuleSupport {
    AdminCommandModule(XrSearchContext plugin, XrCommand owner) {
        super(plugin, owner);
    }

    public void version(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        messages.send(sender, "command.version",
                "version", plugin.getDescription().getVersion(),
                "server", Bukkit.getBukkitVersion(),
                "compat", Compat.compatName()
                        + " | CE " + (CraftEngineHook.isEnabled() ? "已挂钩" : "未启用")
                        + " | IA " + (ItemsAdderHook.isEnabled() ? "已挂钩" : "未启用"));
        return;
    }


    public void reload(final CommandSender sender, String[] args, String sub) {
        final long start = System.currentTimeMillis();
        try {
            plugin.reloadAllAsync(new java.util.function.Consumer<Boolean>() {
                @Override
                public void accept(Boolean ok) {
                    // reloadAll 会整体替换 Messages 快照，重新取一次才能显示新语言文件里的文本。
                    if (Boolean.TRUE.equals(ok)) {
                        plugin.getMessages().send(sender, "general.reload",
                                "time", String.valueOf(System.currentTimeMillis() - start));
                    } else {
                        plugin.getMessages().send(sender, "general.reload-busy");
                    }
                }
            });
        } catch (Throwable exception) {
            plugin.getMessages().send(sender, "general.reload-failed", "error", exception.getMessage());
        }
        return;
    }


    public void status(CommandSender sender, String[] args, String sub) {
        sendStatus(sender);
        return;
    }


    public void migrate(final CommandSender sender, String[] args, String sub) {
        if (plugin.isStorageDegraded()) {
            sender.sendMessage(Text.color("&c当前处于 YAML 降级状态，无法回迁。请先恢复数据库并重启，再执行 /xrs migrate。"));
            return;
        }
        // 回迁包含完整 data.yml 解析与 JDBC 批量写入，绝不能在主线程同步执行。
        Scheduler.runAsync(new Runnable() {
            @Override
            public void run() {
                final int migrated = plugin.migrateYamlToDatabase();
                Runnable feedback = new Runnable() {
                    @Override
                    public void run() {
                        if (migrated < 0) {
                            sender.sendMessage(Text.color("&c回迁失败：当前不是可用的 SQL 存储，或 data.yml 不存在/不可读。"));
                        } else {
                            sender.sendMessage(Text.color("&a已从 data.yml 合并 &e" + migrated + " &a条冷却记录到数据库。"));
                        }
                    }
                };
                try {
                    Scheduler.run(feedback);
                } catch (Throwable refused) {
                    // 调度失败必须失败关闭：异步线程不能直接触碰主线程状态，也不谎报成功。
                    plugin.getLogger().warning("命令反馈调度失败（已放弃主线程回调）: " + refused.getMessage());
                }
            }
        });
        return;
    }


    public void compat(CommandSender sender, String[] args, String sub) {
        if (args.length >= 2 && args[1].equalsIgnoreCase("backup-list")) {
            if (!canManageBackups(sender)) {
                plugin.getMessages().send(sender, "general.no-permission");
                return;
            }
            handleBackup(sender, new String[]{"backup", "list"});
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("rollback")) {
            if (!canManageBackups(sender)) {
                plugin.getMessages().send(sender, "general.no-permission");
                return;
            }
            handleBackup(sender, new String[]{"backup", "restore", args[2]});
            return;
        }
        handleCompat(sender);
        return;
    }


    /**
     * 人工对账：列出无法自动判定经济状态的领奖记录，并由管理员显式处理。
     * <p>
     * 用法：{@code /xrs claims list}、{@code /xrs claims refund <operationId>}、
     * {@code /xrs claims writeoff <operationId>}、{@code /xrs claims confirm-credited <operationId>}、
     * {@code /xrs claims confirm-not-credited <operationId>}、
     * {@code /xrs claims confirm-attempt-failed <operationId> <reason>}。
     * r10：确认已到账先查 provider 回执，FALSE 明确拒绝且不改 WAL/余额，仅 TRUE/无结论可补终态；
     * REFUND_RETRY_FAILED（明确失败已落盘）与 provider FALSE 的未决 attempt 可经新的显式授权
     * 生成 attempt+1 并最多调用一次 deposit；转换后崩溃的 REFUND_RETRYING/UNKNOWN 无回执时需先由
     * confirm-attempt-failed 独立核对落盘，再新授权推进。命令反馈区分“结算成功 / 未发起已拒绝 /
     * 结果未知需核对”，每次人工决定写入固定审计 ID 的幂等审计文件。
     */
    public void claims(final CommandSender sender, String[] args, String sub) {
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        if ("list".equals(action)) {
            java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> queue =
                    plugin.getSearchManager().pendingReconciliations();
            if (queue.isEmpty()) {
                plugin.getMessages().send(sender, "claims.list-empty");
                return;
            }
            plugin.getMessages().send(sender, "claims.list-header",
                    "count", String.valueOf(queue.size()));
            for (com.xrsearch.storage.ClaimJournal.ClaimRecord record : queue) {
                plugin.getMessages().sendRaw(sender, "claims.list-line",
                        "op", record.operationId,
                        "player", String.valueOf(record.owner),
                        "point", record.pointKey,
                        "cost", String.valueOf(record.cost),
                        "before", formatBalance(record.balanceBefore),
                        "state", record.state.name(),
                        "attempt", String.valueOf(record.refundAttempt),
                        "refund_before", formatBalance(record.balanceBeforeRefund));
            }
            return;
        }
        final boolean confirmCredited = "confirm-credited".equals(action);
        final boolean confirmNotCredited = "confirm-not-credited".equals(action);
        final boolean confirmAttemptFailed = "confirm-attempt-failed".equals(action);
        final boolean refund = "refund".equals(action);
        final boolean writeoff = "writeoff".equals(action);
        if (!refund && !writeoff && !confirmCredited && !confirmNotCredited && !confirmAttemptFailed) {
            plugin.getMessages().send(sender, "claims.usage");
            return;
        }
        if (args.length < 3 || (confirmAttemptFailed && args.length < 4)) {
            plugin.getMessages().send(sender, "claims.usage");
            return;
        }
        final String operationId = args[2];
        String reasonText = "";
        if (confirmAttemptFailed) {
            StringBuilder joined = new StringBuilder();
            for (int i = 3; i < args.length; i++) {
                if (joined.length() > 0) {
                    joined.append(' ');
                }
                joined.append(args[i]);
            }
            reasonText = joined.toString();
        }
        final String reason = reasonText;
        final String actor = sender.getName();
        // 退款/回滚都要碰经济插件与 WAL 文件，必须离开主线程。
        Scheduler.runAsync(new Runnable() {
            @Override
            public void run() {
                String messageKey;
                if (confirmCredited) {
                    com.xrsearch.search.ManualReconciliationResult result =
                            plugin.getSearchManager().confirmRefundCreditedResult(operationId, actor);
                    messageKey = result == com.xrsearch.search.ManualReconciliationResult.SETTLED
                            ? "claims.confirm-credited-ok"
                            : (result == com.xrsearch.search.ManualReconciliationResult.REJECTED
                                    ? "claims.confirm-credited-rejected"
                                    : "claims.confirm-credited-unknown");
                } else if (confirmNotCredited) {
                    com.xrsearch.search.ManualReconciliationResult result =
                            plugin.getSearchManager().confirmRefundNotCreditedAndRetryResult(operationId, actor);
                    messageKey = result == com.xrsearch.search.ManualReconciliationResult.SETTLED
                            ? "claims.confirm-not-credited-ok"
                            : (result == com.xrsearch.search.ManualReconciliationResult.REJECTED
                                    ? "claims.confirm-not-credited-rejected"
                                    : "claims.confirm-not-credited-unknown");
                } else if (confirmAttemptFailed) {
                    com.xrsearch.search.ManualReconciliationResult result =
                            plugin.getSearchManager().confirmRefundAttemptFailedResult(operationId, actor, reason);
                    messageKey = result == com.xrsearch.search.ManualReconciliationResult.SETTLED
                            ? "claims.confirm-attempt-failed-ok"
                            : (result == com.xrsearch.search.ManualReconciliationResult.REJECTED
                                    ? "claims.confirm-attempt-failed-rejected"
                                    : "claims.confirm-attempt-failed-unknown");
                } else {
                    boolean done = plugin.getSearchManager().resolveReconciliation(operationId, refund, actor);
                    messageKey = done ? (refund ? "claims.refund-ok" : "claims.writeoff-ok") : "claims.failed";
                }
                final String finalMessageKey = messageKey;
                Runnable feedback = new Runnable() {
                    @Override
                    public void run() {
                        plugin.getMessages().send(sender, finalMessageKey, "op", operationId);
                    }
                };
                try {
                    Scheduler.run(feedback);
                } catch (Throwable refused) {
                    plugin.getLogger().warning("领奖对账反馈调度失败（已放弃主线程回调）: " + refused.getMessage());
                }
            }
        });
        return;
    }

    /** 余额快照展示：NaN 表示崩溃时读不到余额（未写入第 7 列）。 */
    private static String formatBalance(double balance) {
        return Double.isNaN(balance) ? "未知" : String.valueOf(balance);
    }


    public void backup(CommandSender sender, String[] args, String sub) {
        handleBackup(sender, args);
        return;
    }


    public void clean(final CommandSender sender, String[] args, String sub) {
        final long cleanBefore = System.currentTimeMillis() - 30L * 24L * 3600L * 1000L;
        // 一次性/超长冷却点位的旧记录不能被“清理过期数据”误删，先做保守保护。
        final java.util.Set<String> preserve =
                plugin.getSearchManager().preserveKeysForClean(cleanBefore);
        // SQL 清理涉及 SELECT DISTINCT + 批量 DELETE，必须离开主线程。
        Scheduler.runAsync(new Runnable() {
            @Override
            public void run() {
                final com.xrsearch.storage.Storage.DeleteResult cleanedResult =
                        plugin.getStorage().cleanChecked(cleanBefore, preserve);
                Runnable finish = new Runnable() {
                    @Override
                    public void run() {
                        if (cleanedResult == null || !cleanedResult.success) {
                            plugin.getMessages().send(sender, "general.reload-failed",
                                    "error", "过期冷却清理失败，请稍后重试");
                            return;
                        }
                        // cleanInvalidAsync 修改内存点位后异步删库，成功后才发送提示（P0-01/P1-05）。
                        plugin.getSearchManager().cleanInvalidAsync(new java.util.function.Consumer<Integer>() {
                            @Override
                            public void accept(Integer invalid) {
                                if (invalid == null || invalid.intValue() < 0) {
                                    plugin.getMessages().send(sender, "general.reload-failed",
                                            "error", "失效点位冷却清理失败，请稍后重试");
                                    return;
                                }
                                plugin.getMessages().send(sender, "command.cleaned",
                                        "count", String.valueOf(cleanedResult.affected + invalid.intValue()));
                                if (invalid.intValue() > 0) {
                                    plugin.getMessages().send(sender, "command.cleaned-invalid",
                                            "count", String.valueOf(invalid.intValue()));
                                }
                            }
                        });
                    }
                };
                try {
                    Scheduler.run(finish);
                } catch (Throwable refused) {
                    plugin.getLogger().warning("清理结果回调调度失败（已放弃主线程回调）: " + refused.getMessage());
                }
            }
        });
        return;
    }


    /** 备份管理独立权限：仅有 info/status 权限的主体不得通过兼容子命令读取或恢复备份。 */
    private static boolean canManageBackups(CommandSender sender) {
        return sender != null && (sender instanceof ConsoleCommandSender
                || sender.hasPermission("xrsearch.command.backup")
                || sender.hasPermission("xrsearch.admin"));
    }

    /** 备份、列出或恢复 config/loot/points；文件 IO 全部在异步线程执行，恢复后的重载回到主线程。 */
    private void handleBackup(final CommandSender sender, String[] args) {
        final Messages messages = plugin.getMessages();
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "create";
        if (action.equals("list")) {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    final List<String> backups = BackupUtil.list(plugin);
                    Runnable feedback = new Runnable() {
                        @Override
                        public void run() {
                            messages.sendRaw(sender, "command.backup-list-header", "count", String.valueOf(backups.size()));
                            if (backups.isEmpty()) {
                                messages.sendRaw(sender, "command.backup-empty");
                                return;
                            }
                            for (String name : backups) {
                                messages.sendRaw(sender, "command.backup-list-line", "name", name);
                            }
                        }
                    };
                    scheduleFeedback(feedback);
                }
            });
            return;
        }
        if (action.equals("restore") || action.equals("rollback")) {
            if (args.length < 3) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            if (!BackupUtil.isSafeName(args[2])) {
                messages.send(sender, "command.backup-invalid", "name", args[2]);
                return;
            }
            final CommandSender backupSender = sender;
            final String backupName = args[2];
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    final boolean restored = BackupUtil.restore(plugin, backupName);
                    Runnable finish = new Runnable() {
                        @Override
                        public void run() {
                            if (!restored) {
                                sendToSender(backupSender, "command.backup-not-found", "name", backupName);
                                return;
                            }
                            // 恢复后的重载也走异步文件构建与主线程回调（P0-02）。
                            plugin.reloadAllAsync(new java.util.function.Consumer<Boolean>() {
                                @Override
                                public void accept(Boolean reloaded) {
                                    if (Boolean.TRUE.equals(reloaded)) {
                                        sendToSender(backupSender, "command.backup-restored", "name", backupName);
                                    } else {
                                        sendToSender(backupSender, "command.backup-restored-reload-failed", "name", backupName);
                                    }
                                }
                            });
                        }
                    };
                    try {
                        Scheduler.run(finish);
                    } catch (Throwable refused) {
                        plugin.getLogger().warning("恢复后重载回调调度失败（已放弃主线程回调）: " + refused.getMessage());
                    }
                }
            });
            return;
        }
        if (!action.equals("create")) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        Scheduler.runAsync(new Runnable() {
            @Override
            public void run() {
                final String name;
                final String error;
                try {
                    name = BackupUtil.create(plugin);
                    error = null;
                } catch (Throwable exception) {
                    scheduleFeedback(new Runnable() {
                        @Override
                        public void run() {
                            messages.send(sender, "command.backup-failed", "error", exception.getMessage());
                        }
                    });
                    return;
                }
                scheduleFeedback(new Runnable() {
                    @Override
                    public void run() {
                        messages.send(sender, "command.backup-created", "name", name);
                    }
                });
            }
        });
    }

    /** 异步任务完成后把反馈切回主线程；调度器已关闭时直接执行。 */
    private void scheduleFeedback(final Runnable feedback) {
        try {
            Scheduler.run(feedback);
        } catch (Throwable refused) {
            // 失败关闭：绝不从异步线程直接执行主线程反馈。
            if (plugin != null) {
                plugin.getLogger().warning("命令反馈调度失败（已放弃主线程回调）: " + refused.getMessage());
            }
        }
    }

    /** 输出轻量兼容诊断，不读写数据库、不执行任何奖励。 */
    private void handleCompat(CommandSender sender) {
        Messages messages = plugin.getMessages();
        List<LootTable> tables = new ArrayList<LootTable>(plugin.getLootManager().getTables());
        int entries = 0;
        int emptyTables = 0;
        int missingCollections = 0;
        for (LootTable table : tables) {
            entries += table.getEntries().size();
            // “空表”必须按真正可发放的内容判断：只有消息奖励的表也是可用的，
            // 不能因为 entries/collections 为空就误报为空表。
            if (table.getEntries().isEmpty() && table.getCollections().isEmpty()
                    && table.getCommands().isEmpty() && table.getMessages().isEmpty()
                    && table.getMoney() <= 0.0D && table.getExp() <= 0) {
                emptyTables++;
            }
            for (String collection : table.getCollections()) {
                if (!plugin.getLootManager().exists(collection)) {
                    missingCollections++;
                }
            }
        }
        messages.sendRaw(sender, "command.compat-header");
        sendInfoLine(sender, "版本", plugin.getDescription().getVersion());
        sendInfoLine(sender, "服务端", Bukkit.getBukkitVersion());
        sendInfoLine(sender, "兼容模式", Compat.compatName());
        sendInfoLine(sender, "存储", plugin.getSettings().storageType);
        sendInfoLine(sender, "战利品表", String.valueOf(tables.size()));
        sendInfoLine(sender, "条目总数", String.valueOf(entries));
        sendInfoLine(sender, "空表", String.valueOf(emptyTables));
        sendInfoLine(sender, "失效子奖池", String.valueOf(missingCollections));
        sendInfoLine(sender, "绑定点位", String.valueOf(plugin.getSearchManager().getPoints().size()));
        sendInfoLine(sender, "虚拟点位键", String.valueOf(plugin.getSearchManager().virtualKeyCount()));
        sendInfoLine(sender, "网页编辑器",
                plugin.getWebEditor() == null || !plugin.getWebEditor().isRunning() ? "未启动" : "已启动");
        sendInfoLine(sender, "挂钩",
                "Vault=" + onOff(VaultHook.isEnabled())
                        + " PAPI=" + onOff(PlaceholderHook.isEnabled())
                        + " WG=" + onOff(WorldGuardHook.isEnabled())
                        + " CE=" + onOff(CraftEngineHook.isEnabled())
                        + " IA=" + onOff(ItemsAdderHook.isEnabled()));
    }

    /** /xrs status：把最容易误判的存储降级、会话数和网页监听状态直接打出来。 */
    private void sendStatus(CommandSender sender) {
        sender.sendMessage(Text.color("&8&m--------&r &bXrSearch 状态 &8&m--------"));
        sender.sendMessage(Text.color("&7版本: &f" + plugin.getDescription().getVersion()
                + " &8| &7服务端: &f" + Bukkit.getBukkitVersion()));
        sender.sendMessage(Text.color("&7存储: &f" + plugin.getStorageStatus()));
        if (plugin.isStorageDegraded()) {
            sender.sendMessage(Text.color("&c警告: 数据库与 YAML 可能分离；恢复数据库后执行 /xrs migrate 合并。"));
        }
        sender.sendMessage(Text.color("&7战利品表: &f" + plugin.getLootManager().getTables().size()
                + " &8| &7搜刮点: &f" + plugin.getSearchManager().size()
                + " &8| &7会话: &f" + plugin.getSearchManager().activeSessions()));
        WebEditorServer web = plugin.getWebEditor();
        sender.sendMessage(Text.color("&7网页编辑器: &f"
                + (web != null && web.isRunning() ? "运行中" : "未运行")
                + " &8| &7地址: &f" + (web != null && web.isRunning() ? web.redactedUrl() : "无")));
    }
}
