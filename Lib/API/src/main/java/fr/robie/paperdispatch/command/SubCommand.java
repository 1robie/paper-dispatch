package fr.robie.paperdispatch.command;

import com.google.common.base.Preconditions;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import fr.robie.paperdispatch.flag.Flag;
import fr.robie.paperdispatch.flag.FlagContext;
import fr.robie.paperdispatch.flag.Flags;
import fr.robie.paperdispatch.requirement.CommandRequirement;
import fr.robie.paperdispatch.requirement.PermissionRequirement;
import fr.robie.paperdispatch.requirement.PlayerOnlyRequirement;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Abstract base for a command or sub-command. Supports:
 * <ul>
 *   <li>Nested sub-commands via {@link #addSubCommand}</li>
 *   <li>Named arguments (required / optional) via {@link #addRequiredArgument}
 *       and {@link #addOptionalArgument}</li>
 *   <li>Flags ({@code --option}) via {@link #addFlag} / {@link #addFlags}</li>
 *   <li>Requirements ({@link #addRequirement}, {@link #setPermission},
 *       {@link #setPlayerOnly})</li>
 * </ul>
 * Call {@link #build()} to produce the Brigadier tree.
 * <p>
 * <b>Warning — flag complexity:</b> The flag-tree builder materializes one node per
 * <i>ordered subset</i> of the flag set, so that flags can be given in any order and any
 * combination. That grows faster than {@code n!}. Measured node counts for a single command:
 * <table border="1">
 *   <caption>Brigadier nodes generated per command</caption>
 *   <tr><th>bool flags</th><th>no positional args</th><th>2 positional args</th></tr>
 *   <tr><td>3</td><td>16</td><td>33</td></tr>
 *   <tr><td>4</td><td>65</td><td>131</td></tr>
 *   <tr><td>5</td><td>326</td><td>653</td></tr>
 *   <tr><td>6</td><td>1957</td><td>—</td></tr>
 * </table>
 * The subtree is attached to every executable node, aliases of nested sub-commands each build
 * their own copy, and the whole tree is serialized into the command packet sent to <b>every
 * client on join</b>. {@link #addFlag(Flag)} logs a warning past
 * {@value #DEFAULT_FLAG_COUNT_WARN_THRESHOLD} flags for this reason — adjust or silence it via
 * {@link #setFlagCountWarnThreshold(int)} once you have measured the cost.
 * Prefer few flags, few aliases on flag-heavy commands, or a single
 * {@link fr.robie.paperdispatch.flag.Flags#argFlag(String, com.mojang.brigadier.arguments.ArgumentType)}
 * carrying several options.
 * <p>
 * <b>Required arguments are all-or-nothing:</b> only the last required argument is executable,
 * so a partially typed chain falls through to Brigadier's "incomplete command" error rather than
 * dispatching with arguments the user never supplied. Flags are likewise only offered once the
 * required chain is complete.
 * <p>
 * <b>Limitation — flags terminate the parse path:</b> flag nodes branch only into other flag
 * nodes, never back into sub-commands. A flag must therefore come last:
 * {@code /cmd sub --verbose} parses, {@code /cmd --verbose sub} does not.
 * <p>
 * <b>Thread-safety:</b> instances of this class are not thread-safe. All
 * mutator methods ({@link #addFlag}, {@link #addFlags}, {@link #addSubCommand},
 * {@link #addRequirement}, {@link #addRequiredArgument}, {@link #addOptionalArgument},
 * etc.) are intended to be called once, single-threaded, during plugin
 * initialization, before {@link #build()} is ever invoked. Calling them
 * concurrently, or after the command has been registered, is not supported.
 *
 * @param <T> the plugin type
 */
public abstract class SubCommand<T extends Plugin> {

    /**
     * Default flag count above which {@link #addFlag(Flag)} warns about the size of the generated
     * Brigadier tree. At 5 flags the subtree is already ~325 nodes per executable node.
     *
     * @see #setFlagCountWarnThreshold(int)
     */
    public static final int DEFAULT_FLAG_COUNT_WARN_THRESHOLD = 4;

    /**
     * Threshold value that suppresses the flag-tree warning entirely. Pass to
     * {@link #setFlagCountWarnThreshold(int)} when you have measured the cost and accepted it —
     * it reads better than an arbitrary large number.
     */
    public static final int FLAG_COUNT_WARN_DISABLED = Integer.MAX_VALUE;

    private int flagCountWarnThreshold = DEFAULT_FLAG_COUNT_WARN_THRESHOLD;

    private boolean greedyWarningEmitted = false;

    @NotNull
    protected String flagValuePrefix = "flag$";

    protected final T plugin;
    private final String name;
    private final Set<String> aliases = new LinkedHashSet<>();

    private final List<SubCommand<T>> subCommands = new ArrayList<>();
    private final List<CommandRequirement<T>> requirements = new ArrayList<>();
    private List<CommandRequirement<T>> inheritedExecutionRequirements = List.of();
    private boolean requiresConfirmation = false;

    private final List<Flag<?>> flags = new ArrayList<>();
    private final List<ExecutableNode<T>> executableNodes = new ArrayList<>();

    private final List<ArgumentBuilder<CommandSourceStack, ?>> requiredArguments = new ArrayList<>();
    private final List<ArgumentBuilder<CommandSourceStack, ?>> optionalArguments = new ArrayList<>();

    /**
     * @param plugin the owning plugin
     * @param name   the command name
     */
    protected SubCommand(@NotNull T plugin, @NotNull String name) {
        Preconditions.checkNotNull(plugin, "Plugin cannot be null");
        Preconditions.checkNotNull(name, "Command name cannot be null");
        checkUsableLabel(name, "Command name");
        this.plugin = plugin;
        this.name = name;
    }

    /**
     * Rejects a label that could never be typed.
     * <p>
     * Brigadier happily builds a literal node for {@code ""} or {@code "two words"}, and the
     * command then silently does nothing: the client splits input on spaces, so no such token is
     * ever produced. Failing at construction turns a dead command into an immediate, obvious
     * error.
     *
     * @param label the literal to validate
     * @param what  what the label is, for the error message
     * @throws IllegalArgumentException if the label is empty or contains whitespace
     */
    private static void checkUsableLabel(@NotNull String label, @NotNull String what) {
        Preconditions.checkArgument(!label.isEmpty(), "%s cannot be empty", what);
        for (int i = 0; i < label.length(); i++) {
            Preconditions.checkArgument(
                    !Character.isWhitespace(label.charAt(i)),
                    "%s '%s' cannot contain whitespace; it could never be matched as a command literal",
                    what, label
            );
        }
    }

    /**
     * @param plugin  the owning plugin
     * @param name    the command name
     * @param aliases alternative names for this command
     */
    protected SubCommand(@NotNull T plugin, @NotNull String name, @NotNull String... aliases) {
        this(plugin, name);
        Preconditions.checkNotNull(aliases, "Aliases cannot be null");
        for (String alias : aliases) {
            Preconditions.checkNotNull(alias, "Alias entry cannot be null");
            checkUsableLabel(alias, "Alias");
        }
        this.aliases.addAll(Arrays.asList(aliases));
    }

    /**
     * @return the owning plugin
     */
    @NotNull
    public T getPlugin() {
        return this.plugin;
    }

    /**
     * @return the command name
     */
    @NotNull
    public String getName() {
        return this.name;
    }

    /**
     * @return an immutable snapshot of the aliases at the time of calling, in declaration order
     */
    @NotNull
    public Collection<String> getAliases() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(this.aliases));
    }

    /**
     * @return an immutable snapshot of nested sub-commands at the time of calling
     */
    @NotNull
    public List<SubCommand<T>> getSubCommands() {
        return List.copyOf(this.subCommands);
    }

    /**
     * @return an immutable snapshot of requirements at the time of calling
     */
    @NotNull
    public List<CommandRequirement<T>> getRequirements() {
        return List.copyOf(this.requirements);
    }

    /**
     * @return an immutable snapshot of registered flags at the time of calling
     */
    @NotNull
    public List<Flag<?>> getFlags() {
        return List.copyOf(this.flags);
    }

    /**
     * Registers a nested sub-command.
     *
     * @param subCommand the sub-command to add
     * @return this instance for chaining
     */
    protected SubCommand<T> addSubCommand(@NotNull SubCommand<T> subCommand) {
        Preconditions.checkNotNull(subCommand, "SubCommand cannot be null");
        this.subCommands.add(subCommand);
        return this;
    }

    /**
     * Registers a requirement that must be met for this command to be executable.
     *
     * @param requirement the requirement to add
     * @return this instance for chaining
     */
    protected SubCommand<T> addRequirement(@NotNull CommandRequirement<T> requirement) {
        Preconditions.checkNotNull(requirement, "CommandRequirement cannot be null");
        this.requirements.add(requirement);
        return this;
    }

    /**
     * Convenience shortcut to restrict this command to in-game players only.
     *
     * @return this instance for chaining
     */
    protected SubCommand<T> setPlayerOnly() {
        return this.addRequirement(new PlayerOnlyRequirement<>());
    }

    /**
     * Convenience shortcut to require a specific Bukkit permission node.
     *
     * @param permission the permission node
     * @return this instance for chaining
     */
    protected SubCommand<T> setPermission(@NotNull String permission) {
        Preconditions.checkNotNull(permission, "Permission cannot be null");
        return this.addRequirement(new PermissionRequirement<>(permission));
    }

    /**
     * Marks this command as <i>restricted</i>, wrapping its requirement predicate with
     * {@link Commands#restricted(Predicate)}.
     * <p>
     * A restricted command cannot be executed from unattended contexts (such as chat
     * click events), and the client shows the player a confirmation warning before
     * running it. This is what vanilla uses to stop sensitive commands like {@code /op}
     * being triggered without the player's knowledge.
     * <p>
     * This works whether other requirements are present: with no requirements the
     * command stays open to everyone, but still gains the restricted behavior.
     *
     * @param requiresConfirmation {@code true} to mark the command restricted
     * @return this instance for chaining
     */
    protected SubCommand<T> setRequiresConfirmation(boolean requiresConfirmation) {
        this.requiresConfirmation = requiresConfirmation;
        return this;
    }

    /**
     * Registers a pre-built flag.
     *
     * @param flag the flag to add
     * @return this instance for chaining
     * @throws IllegalArgumentException if the flag name or alias collides with an existing flag
     */
    protected SubCommand<T> addFlag(@NotNull Flag<?> flag) {
        Preconditions.checkNotNull(flag, "Flag cannot be null");
        this.checkNoCollision(flag);
        this.flags.add(flag);
        this.warnIfFlagTreeIsLarge();
        return this;
    }

    /**
     * Warns once the flag count crosses {@link #getFlagCountWarnThreshold()}, reporting the
     * number of Brigadier nodes the flag subtree will occupy.
     * <p>
     * The generated subtree contains one node per <i>ordered subset</i> of the flag set, which
     * grows faster than {@code n!}. Because that tree is serialized into the command packet
     * sent to every joining client, a silent blow-up is easy to ship and hard to diagnose —
     * so it is surfaced at startup, where it is cheap to notice.
     */
    private void warnIfFlagTreeIsLarge() {
        int count = this.flags.size();
        if (count <= this.flagCountWarnThreshold) return;

        this.plugin.getLogger().warning(
                "Command '" + this.name + "' has " + count + " flags, which expands to roughly "
                        + orderedSubsetCount(count) + " Brigadier nodes per executable node "
                        + "(every ordered subset of the flags is materialised, and this tree is sent to "
                        + "every client). Consider fewer flags, or a single value flag via "
                        + "Flags.argFlag(...) that carries several options."
        );
    }

    /**
     * Counts the non-empty ordered subsets of an {@code n}-element set,
     * i.e. {@code sum(k=1..n) of nPk} — the exact node count of the generated flag subtree
     * when every flag has a single token.
     */
    private static long orderedSubsetCount(int n) {
        long total = 0;
        long permutations = 1;
        for (int k = 1; k <= n; k++) {
            permutations *= (n - k + 1);
            total += permutations;
        }
        return total;
    }

    /**
     * Creates and registers a boolean flag with the given name. Delegates to
     * {@link #addFlag(Flag)} so subclasses only need to override that one method
     * to intercept every flag-registration path (collision checks, logging, etc.).
     *
     * @param name the flag name
     * @return this instance for chaining
     * @throws IllegalArgumentException if the flag name collides with an existing flag
     */
    protected SubCommand<T> addFlag(@NotNull String name) {
        Preconditions.checkNotNull(name, "Flag name cannot be null");
        return this.addFlag(Flags.boolFlag(name));
    }

    /**
     * Registers multiple flags at once.
     *
     * @param flags the flags to add
     * @return this instance for chaining
     */
    protected SubCommand<T> addFlags(@NotNull Flag<?>... flags) {
        Preconditions.checkNotNull(flags, "Flags cannot be null");
        for (Flag<?> flag : flags) {
            this.addFlag(flag);
        }
        return this;
    }

    private void checkNoCollision(@NotNull Flag<?> flag) {
        for (Flag<?> existing : this.flags) {
            if (existing.getName().equals(flag.getName())) {
                throw new IllegalArgumentException("Flag name '" + Flag.toFlagToken(flag.getName()) + "' conflicts with existing flag '" + Flag.toFlagToken(existing.getName()) + "'");
            }
            for (String newAlias : flag.getAliases()) {
                if (existing.getName().equals(newAlias) || existing.getAliases().contains(newAlias)) {
                    throw new IllegalArgumentException("Flag alias '" + Flag.toFlagToken(newAlias) + "' conflicts with existing flag '" + Flag.toFlagToken(existing.getName()) + "'");
                }
            }
            for (String existingAlias : existing.getAliases()) {
                if (flag.getName().equals(existingAlias)) {
                    throw new IllegalArgumentException("Flag name '" + Flag.toFlagToken(flag.getName()) + "' conflicts with existing alias '" + Flag.toFlagToken(existingAlias) + "'");
                }
            }
        }
    }

    /**
     * Adds a required (positional) argument with the given name and type.
     *
     * @param name         the argument name
     * @param argumentType the Brigadier argument type
     * @param <U>          the argument value type
     * @throws IllegalArgumentException if {@code name} starts with the reserved
     *                                   {@link #flagValuePrefix}, which would collide with the
     *                                   synthetic argument names generated internally for value flags
     */
    protected <U> void addRequiredArgument(final @NotNull String name, final @NotNull ArgumentType<U> argumentType) {
        Preconditions.checkNotNull(name, "Argument name cannot be null");
        Preconditions.checkNotNull(argumentType, "Argument type cannot be null");
        this.checkNotReservedName(name);
        this.addRequiredArgument(Commands.argument(name, this.wrapIfFlagAware(argumentType)));
    }

    /**
     * Adds a required argument with its own suggestions, e.g. {@link fr.robie.paperdispatch.suggestion.StaticSuggestions}.
     *
     * @param name         the argument name
     * @param argumentType the Brigadier argument type
     * @param suggestions  the suggestion provider, or {@code null} for the type's own suggestions
     * @param <U>          the argument value type
     */
    protected <U> void addRequiredArgument(final @NotNull String name, final @NotNull ArgumentType<U> argumentType,
                                           final @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
        Preconditions.checkNotNull(name, "Argument name cannot be null");
        Preconditions.checkNotNull(argumentType, "Argument type cannot be null");
        this.checkNotReservedName(name);
        RequiredArgumentBuilder<CommandSourceStack, U> argument = Commands.argument(name, this.wrapIfFlagAware(argumentType));
        if (suggestions != null) {
            argument.suggests(suggestions);
        }
        this.addRequiredArgument(argument);
    }

    /**
     * Adds an optional argument with its own suggestions, e.g. {@link fr.robie.paperdispatch.suggestion.StaticSuggestions}.
     *
     * @param name         the argument name
     * @param argumentType the Brigadier argument type
     * @param suggestions  the suggestion provider, or {@code null} for the type's own suggestions
     * @param <U>          the argument value type
     */
    protected <U> void addOptionalArgument(final @NotNull String name, final @NotNull ArgumentType<U> argumentType,
                                           final @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
        Preconditions.checkNotNull(name, "Argument name cannot be null");
        Preconditions.checkNotNull(argumentType, "Argument type cannot be null");
        this.checkNotReservedName(name);
        RequiredArgumentBuilder<CommandSourceStack, U> argument = Commands.argument(name, this.wrapIfFlagAware(argumentType));
        if (suggestions != null) {
            argument.suggests(suggestions);
        }
        this.addOptionalArgument(argument);
    }

    /**
     * Describes how to run this command and each nested sub-command, one line each, starting
     * with this command: {@code name <required> [optional] [--bool] [--value <value>]}.
     *
     * @return the usage lines, this command first
     */
    @NotNull
    public List<String> getUsages() {
        List<String> usages = new ArrayList<>();
        this.collectUsages(this.name, usages);
        return List.copyOf(usages);
    }

    /**
     * @return the usage line of this command alone
     * @see #getUsages()
     */
    @NotNull
    public String getUsage() {
        return this.getUsages().getFirst();
    }

    private void collectUsages(@NotNull String prefix, @NotNull List<String> usages) {
        StringBuilder line = new StringBuilder(prefix);
        for (ArgumentBuilder<CommandSourceStack, ?> argument : this.requiredArguments) {
            line.append(" <").append(argumentLabel(argument)).append('>');
        }
        for (ArgumentBuilder<CommandSourceStack, ?> argument : this.optionalArguments) {
            line.append(" [").append(argumentLabel(argument)).append(']');
        }
        for (Flag<?> flag : this.flags) {
            line.append(" [").append(Flag.toFlagToken(flag.getName()));
            if (!flag.isBoolFlag()) {
                line.append(" <").append(flag.getName()).append('>');
            }
            line.append(']');
        }
        usages.add(line.toString());
        for (SubCommand<T> sub : this.subCommands) {
            sub.collectUsages(prefix + " " + sub.getName(), usages);
        }
    }

    @NotNull
    private static String argumentLabel(@NotNull ArgumentBuilder<CommandSourceStack, ?> argument) {
        if (argument instanceof RequiredArgumentBuilder<?, ?> required) {
            return required.getName();
        }
        if (argument instanceof LiteralArgumentBuilder<?> literal) {
            return literal.getLiteral();
        }
        return "?";
    }

    /**
     * Adds a required argument from a pre-built Brigadier builder.
     *
     * @param argument the argument builder
     */
    protected void addRequiredArgument(@NotNull ArgumentBuilder<CommandSourceStack, ?> argument) {
        Preconditions.checkNotNull(argument, "Argument cannot be null");
        this.checkNotReservedName(argument);
        argument = this.wrapBuilderType(argument);
        this.addRequiredArgument(argument, this::perform);
    }

    /**
     * Adds a required argument with a custom executor.
     *
     * @param argument the argument builder
     * @param executor the executor to run when this argument path is matched
     */
    protected void addRequiredArgument(
            @NotNull ArgumentBuilder<CommandSourceStack, ?> argument,
            @NotNull ArgumentExecutor<T> executor) {

        argument.executes(ctx -> this.executeWithFlags(executor, ctx));
        this.executableNodes.add(new ExecutableNode<>(argument, executor));
        this.requiredArguments.add(argument);
    }

    /**
     * Adds an optional argument with the given name and type.
     *
     * @param name         the argument name
     * @param argumentType the Brigadier argument type
     * @param <U>          the argument value type
     * @throws IllegalArgumentException if {@code name} starts with the reserved
     *                                   {@link #flagValuePrefix}, which would collide with the
     *                                   synthetic argument names generated internally for value flags
     */
    protected <U> void addOptionalArgument(final @NotNull String name, final @NotNull ArgumentType<U> argumentType) {
        Preconditions.checkNotNull(name, "Argument name cannot be null");
        Preconditions.checkNotNull(argumentType, "Argument type cannot be null");
        this.checkNotReservedName(name);
        this.addOptionalArgument(Commands.argument(name, this.wrapIfFlagAware(argumentType)));
    }

    /**
     * Adds an optional argument from a pre-built Brigadier builder.
     *
     * @param argument the argument builder
     */
    protected void addOptionalArgument(@NotNull ArgumentBuilder<CommandSourceStack, ?> argument) {
        Preconditions.checkNotNull(argument, "Argument cannot be null");
        this.checkNotReservedName(argument);
        argument = this.wrapBuilderType(argument);
        this.addOptionalArgument(argument, this::perform);
    }

    /**
     * Adds an optional argument with a custom executor.
     *
     * @param argument the argument builder
     * @param executor the executor to run when this argument path is matched
     */
    protected void addOptionalArgument(
            @NotNull ArgumentBuilder<CommandSourceStack, ?> argument,
            @NotNull ArgumentExecutor<T> executor) {

        argument.executes(ctx -> this.executeWithFlags(executor, ctx));
        this.executableNodes.add(new ExecutableNode<>(argument, executor));
        this.optionalArguments.add(argument);
    }

    private void checkNotReservedName(@NotNull String name) {
        Preconditions.checkArgument(
                !name.startsWith(this.flagValuePrefix),
                "Argument name '%s' collides with the reserved flag-value prefix '%s' "
                        + "used internally for value-flag arguments; choose a different name "
                        + "or change the prefix via setFlagValuePrefix(...)",
                name, this.flagValuePrefix
        );
    }

    /**
     * Applies {@link #checkNotReservedName(String)} to a pre-built argument builder, so the
     * guard covers the {@link ArgumentBuilder} overloads too and not only the
     * {@code (name, type)} ones.
     */
    private void checkNotReservedName(@NotNull ArgumentBuilder<CommandSourceStack, ?> argument) {
        if (argument instanceof RequiredArgumentBuilder<?, ?> required) {
            this.checkNotReservedName(required.getName());
        }
    }

    /**
     * Re-creates a {@link RequiredArgumentBuilder} whose type is a plain {@link StringArgumentType}
     * so that its type becomes a {@link FlagAwareStringType}, letting flag tokens fall through to
     * the flag-parsing tree instead of being swallowed as string values.
     * <p>
     * Every piece of builder state must be carried over: children ({@code .then(...)}), redirects
     * and forks are just as much part of the caller's intent as the command and suggestions, and
     * dropping them silently truncates the tree the caller asked for.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private ArgumentBuilder<CommandSourceStack, ?> wrapBuilderType(ArgumentBuilder<CommandSourceStack, ?> builder) {
        if (!(builder instanceof RequiredArgumentBuilder argBuilder)) return builder;

        ArgumentType<?> type = argBuilder.getType();
        if (!(type instanceof StringArgumentType stringType)) return builder;

        RequiredArgumentBuilder<CommandSourceStack, Object> newBuilder = (RequiredArgumentBuilder) Commands.argument(
                argBuilder.getName(), new FlagAwareStringType(stringType, this.flags)
        );
        if (argBuilder.getCommand() != null) {
            newBuilder.executes(argBuilder.getCommand());
        }
        if (argBuilder.getRequirement() != null) {
            newBuilder.requires(argBuilder.getRequirement());
        }
        if (argBuilder.getSuggestionsProvider() != null) {
            newBuilder.suggests(argBuilder.getSuggestionsProvider());
        }

        if (argBuilder.getRedirect() != null) {
            newBuilder.forward(argBuilder.getRedirect(), argBuilder.getRedirectModifier(), argBuilder.isFork());
        } else {
            for (CommandNode<CommandSourceStack> child : (Collection<CommandNode<CommandSourceStack>>) argBuilder.getArguments()) {
                newBuilder.then(child);
            }
        }
        return newBuilder;
    }

    @SuppressWarnings("unchecked")
    private <U> ArgumentType<U> wrapIfFlagAware(@NotNull ArgumentType<U> type) {
        if (type instanceof StringArgumentType stringType) {
            return (ArgumentType<U>) new FlagAwareStringType(stringType, this.flags);
        }
        return type;
    }

    /**
     * Implement this method to define the command's behavior. The returned
     * {@link CommandResultType} determines the exit code sent to the caller.
     *
     * @param dispatch the command dispatch context
     * @return the result type
     */
    @NotNull
    protected abstract CommandResultType perform(@NotNull CommandDispatch<T> dispatch);

    /**
     * @return the requirements checked when this command runs rather than hiding it: those
     *         inherited from enclosing commands, then this command's own
     */
    @NotNull
    private List<CommandRequirement<T>> executionRequirements() {
        List<CommandRequirement<T>> result = new ArrayList<>(this.inheritedExecutionRequirements);
        for (CommandRequirement<T> requirement : this.requirements) {
            if (!requirement.hidesCommand()) {
                result.add(requirement);
            }
        }
        return List.copyOf(result);
    }

    /**
     * Checks the visible requirements, sending the first failing one's deny message.
     *
     * @return {@code true} if every requirement is met
     */
    private boolean checkExecutionRequirements(@NotNull CommandSourceStack source) {
        for (CommandRequirement<T> requirement : this.executionRequirements()) {
            if (!requirement.isMet(this.plugin, source)) {
                Component message = requirement.getDenyMessage(this.plugin, source);
                if (message != null) {
                    source.getSender().sendMessage(message);
                }
                return false;
            }
        }
        return true;
    }

    private int executeWithFlags(ArgumentExecutor<T> executor, CommandContext<CommandSourceStack> context) {
        if (!this.checkExecutionRequirements(context.getSource())) {
            return 0;
        }
        try {
            FlagContext flagCtx = this.buildFlagContext(context);
            CommandDispatch<T> dispatch = new CommandDispatch<>(this.plugin, context, flagCtx, this.flags);
            CommandResultType result = executor.execute(dispatch);
            return result == CommandResultType.FAILURE ? 0 : Command.SINGLE_SUCCESS;
        } catch (Exception e) {
            this.plugin.getLogger().log(Level.SEVERE, "Error executing command '" + this.name + "'", e);
            return 0;
        }
    }

    private FlagContext buildFlagContext(CommandContext<CommandSourceStack> context) {
        if (this.flags.isEmpty()) {
            return FlagContext.empty();
        }

        Set<String> matchedNodes = context.getNodes().stream()
                .map(node -> node.getNode().getName())
                .collect(Collectors.toSet());

        Set<String> explicit = new HashSet<>();
        Map<String, Object> values = new HashMap<>();

        for (Flag<?> flag : this.flags) {
            boolean present = this.flagTokens(flag).stream().anyMatch(matchedNodes::contains);
            if (present) {
                explicit.add(flag.getName());
                values.put(flag.getName(), flag.isBoolFlag()
                        ? true
                        : context.getArgument(this.flagValuePrefix + flag.getName(), Object.class));
            } else if (flag.hasDefaultValue()) {
                values.put(flag.getName(), flag.getDefaultValue());
            }
        }

        return new FlagContext(values, explicit);
    }

    /**
     * Returns every literal token (primary name + aliases) that can trigger this flag,
     * consistently formatted via {@link Flag#toFlagToken(String)} for both the name and
     * its aliases so the actual registered tokens always match what collision-error
     * messages describe.
     */
    @NotNull
    private List<String> flagTokens(@NotNull Flag<?> flag) {
        List<String> tokens = new ArrayList<>();
        tokens.add(Flag.toFlagToken(flag.getName()));
        for (String alias : flag.getAliases()) {
            tokens.add(Flag.toFlagToken(alias));
        }
        return tokens;
    }

    /**
     * Retrieves an optional argument value from the command context.
     *
     * @param context      the Brigadier command context
     * @param argumentName the argument name
     * @param type         the expected type
     * @return optional argument value
     * @param <U> the argument value type
     * @deprecated Use {@link CommandDispatch#getOptionalArgument(String, Class)} instead.
     */
    @Deprecated
    @NotNull
    public <U> Optional<U> getOptionalArgumentValue(@NotNull CommandContext<CommandSourceStack> context, @NotNull String argumentName, @NotNull Class<U> type) {
        Preconditions.checkNotNull(context, "CommandContext cannot be null");
        Preconditions.checkNotNull(argumentName, "Argument name cannot be null");
        Preconditions.checkNotNull(type, "Argument type cannot be null");

        try {
            return Optional.ofNullable(context.getArgument(argumentName, type));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Retrieves a required argument value from the command context, falling back
     * to a default if the argument is not present.
     *
     * @param context      the Brigadier command context
     * @param argumentName the argument name
     * @param type         the expected type
     * @param defaultValue the fallback value
     * @return the argument value or {@code defaultValue}
     * @param <U> the argument value type
     * @deprecated Use {@link CommandDispatch#getArgument(String, Class, Object)} instead.
     */
    @NotNull
    @Deprecated
    public <U> U getRequiredArgumentValue(@NotNull CommandContext<CommandSourceStack> context, @NotNull String argumentName, @NotNull Class<U> type, @NotNull U defaultValue) {
        Preconditions.checkNotNull(context, "CommandContext cannot be null");
        Preconditions.checkNotNull(argumentName, "Argument name cannot be null");
        Preconditions.checkNotNull(type, "Argument type cannot be null");
        Preconditions.checkNotNull(defaultValue, "Default value cannot be null");

        try {
            return context.getArgument(argumentName, type);
        } catch (IllegalArgumentException e) {
            return defaultValue;
        }
    }

    /**
     * Builds the Brigadier command tree rooted at this sub-command's literal node.
     *
     * @return the built command node
     */
    public LiteralCommandNode<CommandSourceStack> build() {
        return this.buildCommandNode(this.name, true);
    }

    /**
     * Builds one node per alias of this command.
     * <p>
     * Nested sub-command aliases are included, so an alias behaves exactly like the primary
     * name. Omitting them made {@code /parent child grandchild-alias} work while
     * {@code /parent parent-alias grandchild-alias} did not - an asymmetry nothing documented
     * and nobody would expect. The cost is that each alias duplicates the subtree, which is the
     * same trade the primary name already makes.
     */
    private List<LiteralCommandNode<CommandSourceStack>> buildAliases() {
        return this.aliases.stream()
                .map(alias -> this.buildCommandNode(alias, true))
                .toList();
    }

    /**
     * Builds one literal node and everything beneath it.
     *
     * <p><b>Ordering is load-bearing.</b> {@link ArgumentBuilder#then} calls {@code build()} on
     * the child immediately and stores an immutable snapshot, so anything attached to a builder
     * after it has been {@code then()}'d onto a parent is silently discarded. Flag branches are
     * therefore attached to every argument-level builder before any chaining happens, and both
     * argument chains are assembled tail-first so each node's children are complete before it
     * becomes someone else's child. Reordering either loop drops nodes with no error.
     *
     * @param literal                  the literal token for this node (name or an alias)
     * @param includeSubCommandAliases whether to also build alias nodes for nested sub-commands
     */
    private LiteralCommandNode<CommandSourceStack> buildCommandNode(String literal, boolean includeSubCommandAliases) {
        LiteralArgumentBuilder<CommandSourceStack> builder = Commands.literal(literal);

        List<CommandRequirement<T>> hiding = this.requirements.stream().filter(CommandRequirement::hidesCommand).toList();
        if (!hiding.isEmpty() || this.requiresConfirmation) {
            Predicate<CommandSourceStack> predicate = hiding.isEmpty()
                    ? source -> true
                    : source -> hiding.stream().allMatch(req -> req.isMet(this.plugin, source));

            builder.requires(this.requiresConfirmation ? Commands.restricted(predicate) : predicate);
        }

        List<CommandRequirement<T>> checkedOnExecution = this.executionRequirements();
        for (SubCommand<T> sub : this.subCommands) {
            sub.inheritedExecutionRequirements = checkedOnExecution;
            builder.then(sub.build());
            if (includeSubCommandAliases) {
                sub.buildAliases().forEach(builder::then);
            }
        }

        this.warnIfGreedyValueFlagBlocksOtherFlags();

        if (this.requiredArguments.isEmpty() && this.optionalArguments.isEmpty()) {
            builder.executes(ctx -> this.executeWithFlags(this::perform, ctx));
            this.attachFlagNodesToBuilder(builder);
            return builder.build();
        }

        this.restrictExecutionToCompleteArgumentChains();

        if (this.shouldPutFlagsBeforeArguments()) {
            // A greedy argument eats the rest of the line, so flags can only be reached before
            // it. Every flag branch ends in the same argument chain, and the chain also hangs
            // off the literal for the no-flags case: both "/say --loud hi there" and
            // "/say hi there" parse.
            ArgumentBuilder<CommandSourceStack, ?> chain = this.buildArgumentChain();
            this.attachFlagBranches(builder, this::perform, chain);
            builder.then(chain);
            if (this.requiredArguments.isEmpty()) {
                builder.executes(ctx -> this.executeWithFlags(this::perform, ctx));
            }
            return builder.build();
        }

        this.attachFlagNodes();

        ArgumentBuilder<CommandSourceStack, ?> chain = this.buildArgumentChain();

        if (this.requiredArguments.isEmpty()) {
            builder.executes(ctx -> this.executeWithFlags(this::perform, ctx));
            this.attachFlagNodesToBuilder(builder);
        }

        builder.then(chain);
        return builder.build();
    }

    /**
     * Warns when a greedy <i>value flag</i> makes the other flags unreachable.
     * <p>
     * A greedy positional argument is handled by ordering - see
     * {@link #shouldPutFlagsBeforeArguments()} - but a greedy value flag sits inside the flag
     * subtree itself, where it consumes every token that follows, including other flag tokens.
     * {@code /say --message hi there --loud} reads {@code --loud} as part of the message and
     * nothing can reorder that away, because flags may legitimately be given in any order.
     * <p>
     * A warning rather than a rejection: the command still works, it just cannot combine that
     * flag with the others. Emitted once however many aliases follow.
     */
    private void warnIfGreedyValueFlagBlocksOtherFlags() {
        if (this.flags.size() < 2 || this.greedyWarningEmitted) return;

        for (Flag<?> flag : this.flags) {
            if (isGreedyString(flag.getArgumentType())) {
                this.greedyWarningEmitted = true;
                this.plugin.getLogger().warning(
                        "Command '" + this.name + "' declares the greedy string flag '"
                                + Flag.toFlagToken(flag.getName()) + "' alongside "
                                + (this.flags.size() - 1) + " other flag(s). A greedy string consumes "
                                + "the rest of the input, so any flag typed after it is read as part of "
                                + "its value. Give it a quoted string instead, or use it alone."
                );
                return;
            }
        }
    }

    /**
     * Chains the declared arguments into a single builder: required arguments in order, with the
     * optional ones hanging off the last of them.
     * <p>
     * Built tail-first, because {@link ArgumentBuilder#then} snapshots its child immediately -
     * each node's own children must be complete before it becomes someone else's child.
     *
     * @return the head of the chain, or {@code null} if no arguments are declared
     */
    @Nullable
    private ArgumentBuilder<CommandSourceStack, ?> buildArgumentChain() {
        ArgumentBuilder<CommandSourceStack, ?> optionalChain = null;
        for (int i = this.optionalArguments.size() - 1; i >= 0; i--) {
            ArgumentBuilder<CommandSourceStack, ?> current = this.optionalArguments.get(i);
            if (optionalChain != null) {
                current.then(optionalChain);
            }
            optionalChain = current;
        }

        if (this.requiredArguments.isEmpty()) {
            return optionalChain;
        }

        ArgumentBuilder<CommandSourceStack, ?> tail = null;
        for (int i = this.requiredArguments.size() - 1; i >= 0; i--) {
            ArgumentBuilder<CommandSourceStack, ?> current = this.requiredArguments.get(i);
            if (tail == null) {
                if (optionalChain != null) {
                    current.then(optionalChain);
                }
            } else {
                current.then(tail);
            }
            tail = current;
        }
        return tail;
    }

    /**
     * @return {@code true} when flags must be placed ahead of the arguments instead of after
     *         them, i.e. when a greedy argument would otherwise swallow every flag token
     */
    private boolean shouldPutFlagsBeforeArguments() {
        if (this.flags.isEmpty()) return false;
        for (ArgumentBuilder<CommandSourceStack, ?> argument : this.requiredArguments) {
            if (isGreedyString(argument)) return true;
        }
        for (ArgumentBuilder<CommandSourceStack, ?> argument : this.optionalArguments) {
            if (isGreedyString(argument)) return true;
        }
        return false;
    }

    /**
     * @return {@code true} if the builder is a greedy {@link StringArgumentType} argument, i.e.
     *         one that consumes the entire remaining input
     */
    private static boolean isGreedyString(@NotNull ArgumentBuilder<CommandSourceStack, ?> builder) {
        return builder instanceof RequiredArgumentBuilder<?, ?> required && isGreedyString(required.getType());
    }

    /**
     * Unwraps {@link FlagAwareStringType} before testing, since every plain string argument is
     * wrapped in one by the time it reaches the tree.
     */
    private static boolean isGreedyString(@Nullable ArgumentType<?> type) {
        ArgumentType<?> resolved = type instanceof FlagAwareStringType flagAware ? flagAware.delegate() : type;
        return resolved instanceof StringArgumentType string
                && string.getType() == StringArgumentType.StringType.GREEDY_PHRASE;
    }

    private void attachFlagNodes() {
        if (this.flags.isEmpty()) return;

        for (ExecutableNode<T> execNode : this.executableNodes) {
            if (this.isIncompleteRequiredArgument(execNode.builder)) continue;
            this.attachFlagBranches(execNode.builder, execNode.executor);
        }
    }

    /**
     * Makes every required argument except the last one non-executable.
     * <p>
     * Each required argument is given an executor as it is added, because at that point the
     * command does not yet know which one will end up last. Left that way, Brigadier happily
     * dispatches a prefix of the chain: {@code /cmd <a>} would run a command declaring
     * {@code <a> <b>}, and the handler would then throw
     * {@code No such argument 'b' exists on this command} for input the user never typed.
     * A partially typed required chain must instead fall through to Brigadier's own
     * "incomplete command" error.
     * <p>
     * Runs from {@link #buildCommandNode}, so aliases - which build their own node from the same
     * builders - get the same treatment. Idempotent, as the tree is rebuilt on every
     * {@code COMMANDS} lifecycle event.
     */
    private void restrictExecutionToCompleteArgumentChains() {
        for (int index = 0; index < this.requiredArguments.size() - 1; index++) {
            this.requiredArguments.get(index).executes(null);
        }
    }

    /**
     * @return {@code true} if {@code builder} is a required argument that cannot end a command,
     *         i.e. any required argument other than the last
     */
    private boolean isIncompleteRequiredArgument(@NotNull ArgumentBuilder<CommandSourceStack, ?> builder) {
        for (int index = 0; index < this.requiredArguments.size() - 1; index++) {
            if (this.requiredArguments.get(index) == builder) {
                return true;
            }
        }
        return false;
    }

    private void attachFlagNodesToBuilder(LiteralArgumentBuilder<CommandSourceStack> builder) {
        if (this.flags.isEmpty()) return;
        this.attachFlagBranches(builder, this::perform);
    }

    /**
     * Attaches one real brigadier literal node per flag (name + aliases) as a child of
     * {@code parent}, each branching recursively into every other not-yet-used flag so that
     * flags can be supplied in any order/subset. Value flags get a genuine typed argument
     * node (e.g. {@code IntegerArgumentType}) so the client shows native type hints,
     * live validation, and suggestions - exactly like vanilla Minecraft commands.
     */
    private void attachFlagBranches(@NotNull ArgumentBuilder<CommandSourceStack, ?> parent, @NotNull ArgumentExecutor<T> executor) {
        this.attachFlagBranches(parent, executor, null);
    }

    /**
     * @param tail when non-null, the argument chain every flag node continues into, so the flags
     *             sit ahead of the arguments instead of after them. A flag node carrying a tail
     *             is not executable on its own unless the arguments are all optional - the
     *             arguments still have to be supplied.
     */
    private void attachFlagBranches(@NotNull ArgumentBuilder<CommandSourceStack, ?> parent,
                                    @NotNull ArgumentExecutor<T> executor,
                                    @Nullable ArgumentBuilder<CommandSourceStack, ?> tail) {
        if (this.flags.isEmpty()) return;

        for (Flag<?> flag : this.flags) {
            List<Flag<?>> remaining = new ArrayList<>(this.flags);
            remaining.remove(flag);
            for (String token : this.flagTokens(flag)) {
                parent.then(this.buildFlagNode(token, flag, remaining, executor, tail));
            }
        }
    }

    /**
     * Builds the node for a single flag token, branching into every not-yet-used flag so flags
     * can be given in any order.
     *
     * <p><b>For value flags, {@code attachRemainingFlags} must run before
     * {@code literal.then(valueArg)}.</b> {@link ArgumentBuilder#then} snapshots its child
     * immediately, so attaching the follow-on flags afterwards drops them silently and no flag
     * could ever follow a value flag — {@code --count 5 --verbose} would stop parsing.
     *
     * @param token     the literal token for this flag ({@code --name} or {@code -n})
     * @param flag      the flag this node represents
     * @param remaining the flags still available to branch into
     * @param executor  the executor to run when this path is matched
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private ArgumentBuilder<CommandSourceStack, ?> buildFlagNode(
            @NotNull String token,
            @NotNull Flag<?> flag,
            @NotNull List<Flag<?>> remaining,
            @NotNull ArgumentExecutor<T> executor,
            @Nullable ArgumentBuilder<CommandSourceStack, ?> tail) {

        LiteralArgumentBuilder<CommandSourceStack> literal = Commands.literal(token);
        boolean executable = tail == null || this.requiredArguments.isEmpty();

        if (flag.isBoolFlag()) {
            if (executable) {
                literal.executes(ctx -> this.executeWithFlags(executor, ctx));
            }
            this.attachRemainingFlags(literal, remaining, executor, tail);
            if (tail != null) {
                literal.then(tail);
            }
            return literal;
        }

        RequiredArgumentBuilder valueArg = Commands.argument(
                this.flagValuePrefix + flag.getName(), flag.getArgumentType()
        );
        if (executable) {
            valueArg.executes(ctx -> this.executeWithFlags(executor, ctx));
        }
        if (flag.hasSuggestions()) {
            valueArg.suggests(flag.getSuggestionProvider());
        }

        this.attachRemainingFlags(valueArg, remaining, executor, tail);
        if (tail != null) {
            valueArg.then(tail);
        }
        literal.then(valueArg);

        return literal;
    }

    private void attachRemainingFlags(
            @NotNull ArgumentBuilder<CommandSourceStack, ?> parent,
            @NotNull List<Flag<?>> remaining,
            @NotNull ArgumentExecutor<T> executor,
            @Nullable ArgumentBuilder<CommandSourceStack, ?> tail) {

        for (Flag<?> next : remaining) {
            List<Flag<?>> nextRemaining = new ArrayList<>(remaining);
            nextRemaining.remove(next);
            for (String nextToken : this.flagTokens(next)) {
                parent.then(this.buildFlagNode(nextToken, next, nextRemaining, executor, tail));
            }
        }
    }

    /**
     * Functional interface for command execution.
     *
     * @param <T> the plugin type
     */
    @FunctionalInterface
    public interface ArgumentExecutor<T extends Plugin> {
        /**
         * Executes the command.
         *
         * @param dispatch the command dispatch context
         * @return the result type
         * @throws Exception if execution fails
         */
        @NotNull
        CommandResultType execute(CommandDispatch<T> dispatch) throws Exception;
    }

    private record ExecutableNode<T extends Plugin>(
            ArgumentBuilder<CommandSourceStack, ?> builder,
            ArgumentExecutor<T> executor
    ) {}

    /**
     * String argument type that refuses to consume flag tokens, so they fall through to the
     * flag branches instead of being swallowed as a value.
     *
     * <p><b>Note:</b> {@code flags} is the command's <i>live</i> flag list, not a copy — that is
     * deliberate, so flags registered after an argument (as {@code ExempleSubCommand} does) still
     * take effect. The consequence is that this record's {@code equals}/{@code hashCode} vary
     * over the command's construction, so do not use it as a map key or rely on
     * {@link com.mojang.brigadier.tree.ArgumentCommandNode} equality across that window.
     */
    private record FlagAwareStringType(ArgumentType<String> delegate,
                                       List<Flag<?>> flags) implements CustomArgumentType.Converted<String, String> {

        /**
         * Rejects input that matches a registered flag name, allowing the remaining
         * arguments to fall through to the flag-parsing tree.
         */
        @Override
        public @NotNull String convert(@NotNull String nativeValue) throws CommandSyntaxException {
            for (Flag<?> flag : this.flags) {
                if (flag.matches(nativeValue)) {
                    throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownArgument().create();
                }
            }
            return nativeValue;
        }

        @Override
        public @NotNull ArgumentType<String> getNativeType() {
            return this.delegate;
        }

        @Override
        public <S> @NotNull CompletableFuture<Suggestions> listSuggestions(@NotNull CommandContext<S> context, @NotNull SuggestionsBuilder builder) {
            return this.delegate.listSuggestions(context, builder);
        }
    }

    /**
     * Returns the prefix used internally for flag-value argument names in the
     * Brigadier tree. The default is {@code "flag$"}.
     */
    @NotNull
    public String getFlagValuePrefix() {
        return this.flagValuePrefix;
    }

    /**
     * Sets the prefix used internally for flag-value argument names.
     * <p>
     * Must be set before any argument is added: the reserved-name check runs at
     * {@code addRequiredArgument}/{@code addOptionalArgument} time against the prefix current
     * at that moment, so changing it afterwards could retroactively invalidate a name that
     * already passed.
     *
     * @param flagValuePrefix the new prefix (must not be null)
     * @throws IllegalStateException if arguments have already been added
     */
    protected void setFlagValuePrefix(@NotNull String flagValuePrefix) {
        Preconditions.checkNotNull(flagValuePrefix, "flagValuePrefix cannot be null");
        Preconditions.checkArgument(!flagValuePrefix.isEmpty(), "flagValuePrefix cannot be empty");
        Preconditions.checkState(
                this.requiredArguments.isEmpty() && this.optionalArguments.isEmpty(),
                "setFlagValuePrefix(...) must be called before any argument is added, "
                        + "otherwise already-validated argument names could silently start colliding "
                        + "with the new prefix"
        );
        this.flagValuePrefix = flagValuePrefix;
    }

    /**
     * Returns the flag count above which {@link #addFlag(Flag)} warns about the size of the
     * generated Brigadier tree. Defaults to {@link #DEFAULT_FLAG_COUNT_WARN_THRESHOLD}.
     */
    public int getFlagCountWarnThreshold() {
        return this.flagCountWarnThreshold;
    }

    /**
     * Overrides the flag count above which {@link #addFlag(Flag)} warns about the size of the
     * generated Brigadier tree.
     *
     * <p>Raise this — or pass {@link #FLAG_COUNT_WARN_DISABLED} — for a command whose flag cost
     * you have measured and accepted, so the warning stops being noise you learn to ignore.
     * Lower it if you want to be told sooner.
     *
     * <p><b>Call this before adding flags.</b> The check runs inside {@code addFlag}, so raising
     * the threshold afterwards cannot un-emit a warning that already fired. Unlike
     * {@link #setFlagValuePrefix(String)} a late call is merely ineffective rather than
     * incorrect, so it is not rejected.
     *
     * @param flagCountWarnThreshold the new threshold; must not be negative
     * @throws IllegalArgumentException if {@code flagCountWarnThreshold} is negative
     */
    protected void setFlagCountWarnThreshold(int flagCountWarnThreshold) {
        Preconditions.checkArgument(
                flagCountWarnThreshold >= 0,
                "flagCountWarnThreshold cannot be negative (got %s); use FLAG_COUNT_WARN_DISABLED to suppress the warning",
                flagCountWarnThreshold
        );
        this.flagCountWarnThreshold = flagCountWarnThreshold;
    }

    /**
     * Creates a new {@link SubCommandBuilder} for constructing a {@link SubCommand}
     * without subclassing.
     *
     * @param plugin the owning plugin
     * @param name   the command name
     * @return a new builder
     * @param <T> the plugin type
     */
    public static <T extends Plugin> SubCommandBuilder<T> builder(@NotNull T plugin, @NotNull String name) {
        return new SubCommandBuilder<>(plugin, name);
    }

    /**
     * Builder for creating a {@link SubCommand} without subclassing.
     * Use {@link SubCommand#builder(Plugin, String)} to obtain an instance.
     * For commands that need a description, use
     * {@link BaseCommand#builder(Plugin, String)} which returns a
     * {@link fr.robie.paperdispatch.command.BaseCommand.BaseCommandBuilder}.
     *
     * @param <T> the plugin type
     */
    public static class SubCommandBuilder<T extends Plugin> {

        protected final T plugin;
        protected final String name;
        protected final List<String> aliases = new ArrayList<>();
        @Nullable
        protected String flagValuePrefix;
        protected int flagCountWarnThreshold = DEFAULT_FLAG_COUNT_WARN_THRESHOLD;
        protected final List<SubCommand<T>> subCommands = new ArrayList<>();
        protected final List<CommandRequirement<T>> requirements = new ArrayList<>();
        protected boolean requiresConfirmation;
        protected final List<Flag<?>> flags = new ArrayList<>();
        protected final List<ArgumentDefinition> requiredArgs = new ArrayList<>();
        protected final List<ArgumentDefinition> optionalArgs = new ArrayList<>();
        @NotNull
        protected ArgumentExecutor<T> executor = dispatch -> CommandResultType.SUCCESS;

        record ArgumentDefinition(String name, ArgumentType<?> type, @Nullable SuggestionProvider<CommandSourceStack> suggestions) {}

        protected SubCommandBuilder(@NotNull T plugin, @NotNull String name) {
            Preconditions.checkNotNull(plugin, "Plugin cannot be null");
            Preconditions.checkNotNull(name, "Command name cannot be null");
            this.plugin = plugin;
            this.name = name;
        }

        /**
         * Adds an alias for the command.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> alias(@NotNull String... aliases) {
            Preconditions.checkNotNull(aliases, "Aliases array cannot be null");
            for (String alias : aliases) {
                Preconditions.checkNotNull(alias, "Alias entry cannot be null");
            }
            this.aliases.addAll(Arrays.asList(aliases));
            return this;
        }

        /**
         * Overrides the internal flag-value prefix (default {@code "flag$"}).
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> flagValuePrefix(@Nullable String flagValuePrefix) {
            this.flagValuePrefix = flagValuePrefix;
            return this;
        }

        /**
         * Overrides the flag count above which the flag-tree size warning fires
         * (default {@link #DEFAULT_FLAG_COUNT_WARN_THRESHOLD}). Pass
         * {@link #FLAG_COUNT_WARN_DISABLED} to suppress it.
         *
         * <p>Order-independent on the builder: the threshold is applied to the command before
         * any flag is added, whatever order you call the builder methods in.
         *
         * @param flagCountWarnThreshold the new threshold; must not be negative
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> flagCountWarnThreshold(int flagCountWarnThreshold) {
            Preconditions.checkArgument(
                    flagCountWarnThreshold >= 0,
                    "flagCountWarnThreshold cannot be negative (got %s); use FLAG_COUNT_WARN_DISABLED to suppress the warning",
                    flagCountWarnThreshold
            );
            this.flagCountWarnThreshold = flagCountWarnThreshold;
            return this;
        }

        /**
         * Registers a nested sub-command.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> addSubCommand(@NotNull SubCommand<T> subCommand) {
            Preconditions.checkNotNull(subCommand, "SubCommand cannot be null");
            this.subCommands.add(subCommand);
            return this;
        }

        /**
         * Registers a requirement.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> addRequirement(@NotNull CommandRequirement<T> requirement) {
            Preconditions.checkNotNull(requirement, "CommandRequirement cannot be null");
            this.requirements.add(requirement);
            return this;
        }

        /**
         * Restricts the command to in-game players only.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> playerOnly() {
            this.requirements.add(new PlayerOnlyRequirement<>());
            return this;
        }

        /**
         * Requires a specific Bukkit permission node.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> permission(@NotNull String permission) {
            Preconditions.checkNotNull(permission, "Permission cannot be null");
            this.requirements.add(new PermissionRequirement<>(permission));
            return this;
        }

        /**
         * Requires a permission node while keeping the command visible: a sender without it is
         * sent {@code denyMessage} when running the command or any of its sub-commands.
         *
         * @param permission  the permission node
         * @param denyMessage the message sent on failure, or {@code null} to fail silently
         * @return this builder
         * @see CommandRequirement#withDenyMessage(CommandRequirement, Component)
         */
        @NotNull
        public SubCommandBuilder<T> permission(@NotNull String permission, @Nullable Component denyMessage) {
            Preconditions.checkNotNull(permission, "Permission cannot be null");
            this.requirements.add(CommandRequirement.withDenyMessage(new PermissionRequirement<>(permission), denyMessage));
            return this;
        }

        /**
         * Sets whether execution requires explicit confirmation.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> requiresConfirmation(boolean requiresConfirmation) {
            this.requiresConfirmation = requiresConfirmation;
            return this;
        }

        /**
         * Registers a pre-built flag.
         *
         * @return this builder
         * @throws IllegalArgumentException on name/alias collision at build time
         */
        @NotNull
        public SubCommandBuilder<T> addFlag(@NotNull Flag<?> flag) {
            Preconditions.checkNotNull(flag, "Flag cannot be null");
            this.flags.add(flag);
            return this;
        }

        /**
         * Registers multiple flags at once.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> addFlags(@NotNull Flag<?>... flags) {
            Preconditions.checkNotNull(flags, "Flags cannot be null");
            for (Flag<?> flag : flags) {
                Preconditions.checkNotNull(flag, "Flag entry cannot be null");
            }
            this.flags.addAll(Arrays.asList(flags));
            return this;
        }

        /**
         * Adds a required (positional) argument.
         *
         * @param <U> the argument value type
         * @return this builder
         */
        @NotNull
        public <U> SubCommandBuilder<T> addRequiredArgument(@NotNull String name, @NotNull ArgumentType<U> type) {
            Preconditions.checkNotNull(name, "Argument name cannot be null");
            Preconditions.checkNotNull(type, "Argument type cannot be null");
            this.requiredArgs.add(new ArgumentDefinition(name, type, null));
            return this;
        }

        /**
         * Adds an optional argument.
         *
         * @param <U> the argument value type
         * @return this builder
         */
        @NotNull
        public <U> SubCommandBuilder<T> addOptionalArgument(@NotNull String name, @NotNull ArgumentType<U> type) {
            Preconditions.checkNotNull(name, "Argument name cannot be null");
            Preconditions.checkNotNull(type, "Argument type cannot be null");
            this.optionalArgs.add(new ArgumentDefinition(name, type, null));
            return this;
        }

        /**
         * Adds a required argument with its own suggestions.
         *
         * @param suggestions the suggestion provider, or {@code null} for the type's own suggestions
         * @param <U>         the argument value type
         * @return this builder
         */
        @NotNull
        public <U> SubCommandBuilder<T> addRequiredArgument(@NotNull String name, @NotNull ArgumentType<U> type,
                                                            @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
            Preconditions.checkNotNull(name, "Argument name cannot be null");
            Preconditions.checkNotNull(type, "Argument type cannot be null");
            this.requiredArgs.add(new ArgumentDefinition(name, type, suggestions));
            return this;
        }

        /**
         * Adds an optional argument with its own suggestions.
         *
         * @param suggestions the suggestion provider, or {@code null} for the type's own suggestions
         * @param <U>         the argument value type
         * @return this builder
         */
        @NotNull
        public <U> SubCommandBuilder<T> addOptionalArgument(@NotNull String name, @NotNull ArgumentType<U> type,
                                                            @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
            Preconditions.checkNotNull(name, "Argument name cannot be null");
            Preconditions.checkNotNull(type, "Argument type cannot be null");
            this.optionalArgs.add(new ArgumentDefinition(name, type, suggestions));
            return this;
        }

        /**
         * Sets the execution handler for this command.
         *
         * @return this builder
         */
        @NotNull
        public SubCommandBuilder<T> executes(@NotNull ArgumentExecutor<T> executor) {
            Preconditions.checkNotNull(executor, "Executor cannot be null");
            this.executor = executor;
            return this;
        }

        /**
         * Builds the command.
         *
         * @return the constructed {@link SubCommand}
         */
        @NotNull
        public SubCommand<T> build() {
            return new BuiltSubCommand<>(
                    this.plugin, this.name, this.aliases, this.flagValuePrefix,
                    this.flagCountWarnThreshold,
                    this.subCommands, this.requirements, this.requiresConfirmation,
                    this.flags, this.requiredArgs, this.optionalArgs, this.executor
            );
        }
    }

    static <T extends Plugin> void initializeBuilt(
            @NotNull SubCommand<T> cmd,
            @NotNull List<SubCommand<T>> subCommands,
            @NotNull List<CommandRequirement<T>> requirements,
            boolean requiresConfirmation,
            @NotNull List<Flag<?>> flags,
            @NotNull List<SubCommandBuilder.ArgumentDefinition> requiredArgs,
            @NotNull List<SubCommandBuilder.ArgumentDefinition> optionalArgs) {

        for (SubCommand<T> sub : subCommands) {
            cmd.addSubCommand(sub);
        }
        for (CommandRequirement<T> req : requirements) {
            cmd.addRequirement(req);
        }
        cmd.setRequiresConfirmation(requiresConfirmation);
        for (Flag<?> flag : flags) {
            cmd.addFlag(flag);
        }
        for (SubCommandBuilder.ArgumentDefinition arg : requiredArgs) {
            cmd.addRequiredArgument(arg.name(), arg.type(), arg.suggestions());
        }
        for (SubCommandBuilder.ArgumentDefinition arg : optionalArgs) {
            cmd.addOptionalArgument(arg.name(), arg.type(), arg.suggestions());
        }
    }

    private static final class BuiltSubCommand<T extends Plugin> extends SubCommand<T> {

        private final ArgumentExecutor<T> executor;

        BuiltSubCommand(
                T plugin, String name, List<String> aliases, @Nullable String flagValuePrefix,
                int flagCountWarnThreshold,
                List<SubCommand<T>> subCommands, List<CommandRequirement<T>> requirements,
                boolean requiresConfirmation, List<Flag<?>> flags,
                List<SubCommandBuilder.ArgumentDefinition> requiredArgs,
                List<SubCommandBuilder.ArgumentDefinition> optionalArgs,
                ArgumentExecutor<T> executor) {

            super(plugin, name, aliases.toArray(new String[0]));
            this.executor = executor;

            if (flagValuePrefix != null) {
                this.setFlagValuePrefix(flagValuePrefix);
            }
            this.setFlagCountWarnThreshold(flagCountWarnThreshold);

            initializeBuilt(this, subCommands, requirements, requiresConfirmation, flags, requiredArgs, optionalArgs);
        }

        @Override
        @NotNull
        protected CommandResultType perform(@NotNull CommandDispatch<T> dispatch) {
            try {
                return this.executor.execute(dispatch);
            } catch (Exception e) {
                this.plugin.getLogger().log(Level.SEVERE, "Error executing built command '" + this.getName() + "'", e);
                return CommandResultType.FAILURE;
            }
        }
    }

}