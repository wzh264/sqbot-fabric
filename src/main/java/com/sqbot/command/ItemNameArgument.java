package com.sqbot.command;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;

/**
 * 允许多字节字符（中文物品名）的单参数类型。
 *
 * <p>Brigadier 自带的 word() 只认 ASCII 字母数字下划线，输入「不死图腾」会直接报
 * “Expected whitespace to end one argument”，所以这里自己读「到空格为止的任意字符」。</p>
 */
public final class ItemNameArgument implements ArgumentType<String> {
	private static final ItemNameArgument INSTANCE = new ItemNameArgument();

	private ItemNameArgument() {
	}

	public static ItemNameArgument word() {
		return INSTANCE;
	}

	public static String get(CommandContext<?> context, String name) {
		return context.getArgument(name, String.class);
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
		int start = reader.getCursor();
		while (reader.canRead() && !Character.isWhitespace(reader.peek())) {
			reader.skip();
		}
		if (reader.getCursor() == start) {
			throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator().create();
		}
		return reader.getString().substring(start, reader.getCursor());
	}

	@Override
	public Collection<String> getExamples() {
		return List.of("不死图腾", "totem_of_undying", "钻石");
	}

	@Override
	public <S> CompletableFuture<Suggestions> listSuggestions(CommandContext<S> context, SuggestionsBuilder builder) {
		return builder.buildFuture();
	}
}
