package org.mvplugins.multiverse.netherportals.commands;

import org.mvplugins.multiverse.core.command.LegacyAliasCommand;
import org.mvplugins.multiverse.core.command.MVCommandIssuer;
import org.mvplugins.multiverse.core.command.flag.ParsedCommandFlags;
import org.mvplugins.multiverse.core.world.MultiverseWorld;
import org.mvplugins.multiverse.external.acf.commands.annotation.CommandAlias;
import org.mvplugins.multiverse.external.acf.commands.annotation.CommandCompletion;
import org.mvplugins.multiverse.external.acf.commands.annotation.CommandPermission;
import org.mvplugins.multiverse.external.acf.commands.annotation.Description;
import org.mvplugins.multiverse.external.acf.commands.annotation.Flags;
import org.mvplugins.multiverse.external.acf.commands.annotation.Optional;
import org.mvplugins.multiverse.external.acf.commands.annotation.Subcommand;
import org.mvplugins.multiverse.external.acf.commands.annotation.Syntax;
import org.mvplugins.multiverse.external.jakarta.inject.Inject;
import org.mvplugins.multiverse.external.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.netherportals.command.flags.BidirectionalFlag;
import org.mvplugins.multiverse.netherportals.links.LinksManager;
import org.mvplugins.multiverse.netherportals.links.WorldLinkType;
import org.mvplugins.multiverse.netherportals.locale.MVNPi18n;

import static org.mvplugins.multiverse.core.locale.message.MessageReplacement.Replace;
import static org.mvplugins.multiverse.core.locale.message.MessageReplacement.replace;

@Service
class LinkCommand extends NetherPortalsCommand {

    private final LinksManager linksManager;
    private final BidirectionalFlag flags;

    @Inject
    LinkCommand(@NotNull LinksManager linksManager, @NotNull BidirectionalFlag flags) {
        this.linksManager = linksManager;
        this.flags = flags;
    }

    @Subcommand("link")
    @CommandPermission("multiverse.netherportals.link")
    @CommandCompletion("@worldlinktypes @mvworlds:scope=both @mvworlds:scope=both " +
            "@flags:groupName=" + BidirectionalFlag.NAME)
    @Syntax("<nether|end> [fromWorld] <toWorld>")
    @Description("{@@mv-netherportals.link.description}")
    public void onLinkCommand(
            @NotNull MVCommandIssuer issuer,

            @Syntax("<nether|end>")
            @Description("{@@mv-netherportals.link.type.description}")
            @NotNull WorldLinkType worldLinkType,

            @Flags("resolve=issuerAware")
            @Syntax("[fromWorld]")
            @Description("{@@mv-netherportals.link.fromworld.description}")
            @NotNull MultiverseWorld fromWorld,

            @Syntax("<toWorld>")
            @Description("{@@mv-netherportals.link.toworld.description}")
            @NotNull MultiverseWorld toWorld,

            @Optional
            @Syntax("[--bidirectional]")
            @Description("")
            String[] flagArray
    ) {
        ParsedCommandFlags parsedFlags = flags.parse(flagArray);
        boolean isBidirectional = parsedFlags.hasFlag(flags.bidirectional);

        // 链接的内存修改已由 LinksManager 内部加锁完成，命令线程（全局 tick）无需再做额外同步。
        this.linksManager.addWorldLink(fromWorld, toWorld, worldLinkType);
        if (isBidirectional) {
            this.linksManager.addWorldLink(toWorld, fromWorld, worldLinkType);
        }

        // 落盘交给平台异步调度器：Arbor-re 上命令运行在全局 tick 线程，直接写文件会阻塞主循环。
        // 保存失败由 LinksManager.save() 记录日志；此处先按内存结果反馈玩家。
        this.linksManager.saveAsync();

        if (fromWorld.getName().equals(toWorld.getName())) {
            issuer.sendMessage(MVNPi18n.LINK_DISABLED,
                    replace("{linkType}").with(worldLinkType),
                    Replace.WORLD.with(toWorld.getAliasOrName()));
            return;
        }
        issuer.sendMessage(MVNPi18n.LINK_SUCCESS,
                replace("{linkType}").with(worldLinkType),
                replace("{fromWorld}").with(fromWorld.getAliasOrName()),
                replace("{toWorld}").with(toWorld.getAliasOrName()));
        if (isBidirectional) {
            issuer.sendMessage(MVNPi18n.LINK_SUCCESS,
                    replace("{linkType}").with(worldLinkType),
                    replace("{fromWorld}").with(toWorld.getAliasOrName()),
                    replace("{toWorld}").with(fromWorld.getAliasOrName()));
        }
    }

    @Service
    private final static class LegacyAlias extends LinkCommand implements LegacyAliasCommand {
        @Inject
        LegacyAlias(LinksManager linksManager, BidirectionalFlag flags) {
            super(linksManager, flags);
        }

        @Override
        @CommandAlias("mvnplink|mvnpl")
        public void onLinkCommand(MVCommandIssuer issuer,
                                  WorldLinkType worldLinkType,
                                  MultiverseWorld fromWorld,
                                  MultiverseWorld toWorld,
                                  String[] flagArray) {
            super.onLinkCommand(issuer, worldLinkType, fromWorld, toWorld, flagArray);
        }
    }
}
