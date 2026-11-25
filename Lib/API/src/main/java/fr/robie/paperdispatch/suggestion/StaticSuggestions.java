package fr.robie.paperdispatch.suggestion;

import com.google.common.base.Preconditions;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Suggestion providers for a fixed set of values, filtered by the text typed so far
 * (case-insensitive prefix match). Usable for arguments and flags alike.
 */
public final class StaticSuggestions {

    private StaticSuggestions() {
    }

    /**
     * @param values the values to suggest, in order
     * @return a provider suggesting {@code values}
     */
    @NotNull
    public static SuggestionProvider<CommandSourceStack> of(@NotNull String... values) {
        Preconditions.checkNotNull(values, "Suggestion values array cannot be null");
        Preconditions.checkArgument(values.length > 0, "At least one suggestion value is required");
        for (String value : values) {
            Preconditions.checkNotNull(value, "Suggestion value entry cannot be null");
        }
        List<String> copy = List.of(values);
        return (context, builder) -> {
            String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
            for (String value : copy) {
                if (remaining.isEmpty() || value.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                    builder.suggest(value);
                }
            }
            return builder.buildFuture();
        };
    }

    /**
     * @param valuesWithTooltips value to hover-tooltip mappings, suggested in iteration order
     * @return a provider suggesting the keys with their tooltips
     */
    @NotNull
    public static SuggestionProvider<CommandSourceStack> of(@NotNull Map<String, Component> valuesWithTooltips) {
        Preconditions.checkNotNull(valuesWithTooltips, "Suggestion map cannot be null");
        Preconditions.checkArgument(!valuesWithTooltips.isEmpty(), "At least one suggestion value is required");
        valuesWithTooltips.forEach((value, tooltip) -> {
            Preconditions.checkNotNull(value, "Suggestion value cannot be null");
            Preconditions.checkNotNull(tooltip, "Suggestion tooltip cannot be null");
        });
        Map<String, Component> copy = new LinkedHashMap<>(valuesWithTooltips);
        return (context, builder) -> {
            String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
            copy.forEach((value, tooltip) -> {
                if (remaining.isEmpty() || value.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                    builder.suggest(value, MessageComponentSerializer.message().serialize(tooltip));
                }
            });
            return builder.buildFuture();
        };
    }
}
