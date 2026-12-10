package com.netslim;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class CommandHandler implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("status", "player", "reset", "reload", "debug");

    private final NetSlimPlugin plugin;

    CommandHandler(NetSlimPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            this.help(sender, label);
            return true;
        }

        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status" -> {
                this.status(sender);
                yield true;
            }
            case "player" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("用法: /" + label + " player <玩家名>", NamedTextColor.RED));
                    yield true;
                }
                this.player(sender, args[1]);
                yield true;
            }
            case "reset" -> {
                for (PlayerNet net : this.plugin.nets()) {
                    net.resetStats();
                }
                sender.sendMessage(Component.text("NetSlim 统计已清零。", NamedTextColor.GREEN));
                yield true;
            }
            case "reload" -> {
                this.plugin.reloadSettings();
                sender.sendMessage(Component.text("NetSlim 配置已重载。", NamedTextColor.GREEN));
                yield true;
            }
            case "debug" -> {
                boolean next;
                if (args.length >= 2) {
                    boolean value = Boolean.parseBoolean(args[1]);
                    this.plugin.getConfig().set("debug", value);
                    this.plugin.saveConfig();
                    this.plugin.reloadSettings();
                    next = value;
                } else {
                    next = this.plugin.toggleDebug();
                }
                sender.sendMessage(Component.text("NetSlim debug = " + next, NamedTextColor.GREEN));
                yield true;
            }
            default -> {
                this.help(sender, label);
                yield true;
            }
        };
    }

    private void help(CommandSender sender, String label) {
        sender.sendMessage(Component.text("NetSlim", NamedTextColor.AQUA)
                .append(Component.text(" — 下行包合并与背压裁剪", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/" + label + " status", NamedTextColor.YELLOW)
                .append(Component.text(" 全局概况", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/" + label + " player <名字>", NamedTextColor.YELLOW)
                .append(Component.text(" 单玩家详情", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/" + label + " reset", NamedTextColor.YELLOW)
                .append(Component.text(" 清零统计", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/" + label + " reload", NamedTextColor.YELLOW)
                .append(Component.text(" 重载配置", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/" + label + " debug [on|off]", NamedTextColor.YELLOW)
                .append(Component.text(" 调试日志", NamedTextColor.GRAY)));
    }

    private void status(CommandSender sender) {
        long packets = 0;
        long coalesced = 0;
        long trimmed = 0;
        long pressure = 0;
        int underPressure = 0;

        for (PlayerNet net : this.plugin.nets()) {
            packets += net.packets();
            coalesced += net.coalesced();
            trimmed += net.trimmed();
            pressure += net.pressureDropped();
            if (net.currentPressureLevel() > 0) {
                underPressure++;
            }
        }

        sender.sendMessage(Component.text("NetSlim ", NamedTextColor.AQUA)
                .append(Component.text("v" + this.plugin.getPluginMeta().getVersion(), NamedTextColor.GRAY))
                .append(Component.text("  " + (this.plugin.settings().enabled ? "已启用" : "已停用"), NamedTextColor.GREEN)));
        sender.sendMessage(Component.text("在线: " + this.plugin.nets().size()
                + "  压力中: " + underPressure, NamedTextColor.GRAY));
        sender.sendMessage(Component.text("出站包: " + packets
                + "  合并: " + coalesced
                + "  裁剪: " + trimmed
                + "  压力丢弃: " + pressure, NamedTextColor.GRAY));

        int shown = 0;
        for (PlayerNet net : this.plugin.nets()) {
            if (shown++ >= 10) {
                sender.sendMessage(Component.text("...", NamedTextColor.DARK_GRAY));
                break;
            }
            sender.sendMessage(this.line(net));
        }
    }

    private Component line(PlayerNet net) {
        int level = net.currentPressureLevel();
        NamedTextColor color = level == 0 ? NamedTextColor.GREEN
                : level == 1 ? NamedTextColor.YELLOW
                : NamedTextColor.RED;
        String queue = this.queueText(net);
        return Component.text(net.name(), NamedTextColor.WHITE)
                .append(Component.text("  压力" + level, color))
                .append(Component.text("  " + queue, NamedTextColor.DARK_GRAY))
                .append(Component.text("  合并" + net.coalesced()
                        + " 裁剪" + net.trimmed()
                        + " 丢弃" + net.pressureDropped(), NamedTextColor.GRAY));
    }

    private String queueText(PlayerNet net) {
        try {
            var channel = net.channel();
            if (channel == null) {
                return "无连接";
            }
            if (!channel.isWritable()) {
                return "队列满";
            }
            return "剩余 " + (channel.bytesBeforeUnwritable() / 1024L) + " KiB";
        } catch (Throwable ignored) {
            return "未知";
        }
    }

    private void player(CommandSender sender, String name) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            sender.sendMessage(Component.text("找不到在线玩家: " + name, NamedTextColor.RED));
            return;
        }

        PlayerNet net = this.plugin.net(player.getUniqueId());
        if (net == null) {
            sender.sendMessage(Component.text("该玩家尚未建立 NetSlim 状态（可能还没发过包）。", NamedTextColor.YELLOW));
            return;
        }

        sender.sendMessage(Component.text(net.name(), NamedTextColor.AQUA)
                .append(Component.text("  压力等级 " + net.currentPressureLevel(), NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("出站包 " + net.packets()
                + "  合并 " + net.coalesced()
                + "  裁剪 " + net.trimmed()
                + "  压力丢弃 " + net.pressureDropped(), NamedTextColor.GRAY));
        sender.sendMessage(Component.text(this.queueText(net), NamedTextColor.DARK_GRAY));

        for (PacketKind kind : PacketKind.values()) {
            long count = net.kindCount(kind);
            if (count > 0) {
                sender.sendMessage(Component.text("  " + kind.name() + ": " + count, NamedTextColor.DARK_GRAY));
            }
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> result = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    result.add(sub);
                }
            }
            return result;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("player")) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    names.add(player.getName());
                }
            }
            return names;
        }
        return List.of();
    }
}
