package fr.robie.paperdispatch.requirement;

import com.google.common.base.Preconditions;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * A predicate checked at command-build time to determine whether a
 * {@link io.papermc.paper.command.brigadier.CommandSourceStack} is allowed to
 * execute a command or sub-command.
 * <p>
 * Multiple requirements are combined with AND logic. Built-in implementations
 * include {@link PermissionRequirement} and {@link PlayerOnlyRequirement}.
 * <p>
 * By default a requirement <i>hides</i> the command: it becomes the Brigadier node's
 * {@code requires} predicate, so a source that fails it neither sees nor can run the command.
 * A requirement whose {@link #hidesCommand()} returns {@code false} leaves the command visible
 * and is checked when the command runs instead; a failing source is sent
 * {@link #getDenyMessage(Plugin, CommandSourceStack)} and the command does not execute. Such a
 * requirement also applies to every nested sub-command. Wrap any requirement this way with
 * {@link #withDenyMessage(CommandRequirement, Component)}.
 *
 * @param <T> the plugin type
 */
public interface CommandRequirement<T extends Plugin> {
    /**
     * Checks whether the given source satisfies this requirement.
     *
     * @param plugin the plugin instance
     * @param source the command source to check
     * @return {@code true} if the source is allowed
     */
    boolean isMet(@NotNull T plugin, @NotNull CommandSourceStack source);

    /**
     * @return {@code true} (the default) to hide the command from sources failing this
     *         requirement, {@code false} to keep it visible and check it on execution
     */
    default boolean hidesCommand() {
        return true;
    }

    /**
     * The message sent to a source that fails this requirement when it is checked on execution.
     * Ignored for requirements that hide the command.
     *
     * @param plugin the plugin instance
     * @param source the command source that failed the requirement
     * @return the message, or {@code null} to fail silently
     */
    @Nullable
    default Component getDenyMessage(@NotNull T plugin, @NotNull CommandSourceStack source) {
        return null;
    }

    /**
     * Wraps a requirement so the command stays visible and a source failing it is sent
     * {@code denyMessage} instead.
     *
     * @param requirement the requirement to check
     * @param denyMessage the message sent on failure, or {@code null} to fail silently
     * @param <T>         the plugin type
     * @return a visible requirement
     */
    @NotNull
    static <T extends Plugin> CommandRequirement<T> withDenyMessage(@NotNull CommandRequirement<T> requirement,
                                                                     @Nullable Component denyMessage) {
        Preconditions.checkNotNull(requirement, "CommandRequirement cannot be null");
        return new CommandRequirement<>() {
            @Override
            public boolean isMet(@NotNull T plugin, @NotNull CommandSourceStack source) {
                return requirement.isMet(plugin, source);
            }

            @Override
            public boolean hidesCommand() {
                return false;
            }

            @Override
            public @Nullable Component getDenyMessage(@NotNull T plugin, @NotNull CommandSourceStack source) {
                return denyMessage;
            }
        };
    }
}
