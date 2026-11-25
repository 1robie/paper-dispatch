package fr.robie.paperdispatch.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import fr.robie.paperdispatch.flag.Flags;
import fr.robie.paperdispatch.suggestion.StaticSuggestions;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.plugin.PluginMock;
import org.mockito.Mockito;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers what a command built from data (configuration files) needs: visible requirements with a
 * deny message, per-argument suggestions, and generated usage lines.
 */
class DataDrivenCommandTest {

    private Plugin plugin;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
        this.plugin = PluginMock.builder().withPluginName("TestPlugin").build();
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    private static CommandSourceStack source(CommandSender sender) {
        CommandSourceStack source = Mockito.mock(CommandSourceStack.class);
        when(source.getSender()).thenReturn(sender);
        return source;
    }

    private static CommandDispatcher<CommandSourceStack> dispatcher(BaseCommand<Plugin> command) {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.getRoot().addChild(command.build());
        return dispatcher;
    }

    @Test
    @DisplayName("A permission with a deny message keeps the node visible and denies on execution")
    void testDenyMessage() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Component deny = Component.text("nope");
        BaseCommand<Plugin> command = BaseCommand.builder(this.plugin, "guarded")
                .permission("guarded.use", deny)
                .executes(d -> {
                    runs.incrementAndGet();
                    return CommandResultType.SUCCESS;
                })
                .build();

        CommandSender denied = Mockito.mock(CommandSender.class);
        when(denied.hasPermission("guarded.use")).thenReturn(false);
        CommandSourceStack deniedSource = source(denied);

        assertTrue(command.build().getRequirement().test(deniedSource),
                "the node must stay visible to a sender lacking the permission");

        assertEquals(0, dispatcher(command).execute("guarded", deniedSource));
        assertEquals(0, runs.get());
        verify(denied).sendMessage(deny);

        CommandSender allowed = Mockito.mock(CommandSender.class);
        when(allowed.hasPermission("guarded.use")).thenReturn(true);
        assertEquals(1, dispatcher(command).execute("guarded", source(allowed)));
        assertEquals(1, runs.get());
        verify(allowed, never()).sendMessage(Mockito.any(Component.class));
    }

    @Test
    @DisplayName("A visible requirement also guards nested sub-commands")
    void testDenyMessageInherited() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        SubCommand<Plugin> child = SubCommand.builder(this.plugin, "child")
                .executes(d -> {
                    runs.incrementAndGet();
                    return CommandResultType.SUCCESS;
                })
                .build();
        BaseCommand<Plugin> command = BaseCommand.builder(this.plugin, "parent")
                .permission("parent.use", Component.text("denied"))
                .addSubCommand(child)
                .build();

        CommandSender denied = Mockito.mock(CommandSender.class);
        when(denied.hasPermission("parent.use")).thenReturn(false);

        assertEquals(0, dispatcher(command).execute("parent child", source(denied)));
        assertEquals(0, runs.get());
        verify(denied).sendMessage(Component.text("denied"));
    }

    @Test
    @DisplayName("A plain permission still hides the node")
    void testPlainPermissionHides() {
        BaseCommand<Plugin> command = BaseCommand.builder(this.plugin, "hidden")
                .permission("hidden.use")
                .build();

        CommandSender denied = Mockito.mock(CommandSender.class);
        when(denied.hasPermission("hidden.use")).thenReturn(false);

        assertFalse(command.build().getRequirement().test(source(denied)));
    }

    @Test
    @DisplayName("Argument suggestions from the builder are offered and filtered")
    void testArgumentSuggestions() throws Exception {
        BaseCommand<Plugin> command = BaseCommand.builder(this.plugin, "punish")
                .addRequiredArgument("reason", StringArgumentType.word(), StaticSuggestions.of("cheat", "chat", "skin"))
                .build();

        CommandDispatcher<CommandSourceStack> dispatcher = dispatcher(command);
        CommandSender sender = Mockito.mock(CommandSender.class);
        Suggestions suggestions = dispatcher.getCompletionSuggestions(dispatcher.parse("punish ch", source(sender))).get();

        assertEquals(List.of("chat", "cheat"), suggestions.getList().stream().map(Suggestion::getText).sorted().toList());
    }

    @Test
    @DisplayName("Usage lines list arguments, flags and nested sub-commands")
    void testUsages() {
        SubCommand<Plugin> history = SubCommand.builder(this.plugin, "history")
                .addRequiredArgument("target", StringArgumentType.word())
                .build();
        BaseCommand<Plugin> command = BaseCommand.builder(this.plugin, "punish")
                .addRequiredArgument("target", StringArgumentType.word())
                .addOptionalArgument("days", IntegerArgumentType.integer())
                .addFlags(Flags.boolFlag("silent"), Flags.intFlag("duration"))
                .addSubCommand(history)
                .build();

        assertEquals(List.of(
                "punish <target> [days] [--silent] [--duration <duration>]",
                "punish history <target>"
        ), command.getUsages());
        assertEquals("punish <target> [days] [--silent] [--duration <duration>]", command.getUsage());
    }
}
