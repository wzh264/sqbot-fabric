package com.sqbot.util;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * 聊天提示的简单富文本模板：{@code <g>…</g>} 之间的文字会渲染成高亮绿色（原版 {@link ChatFormatting#GREEN}），
 * {@code <r>…</r>} 之间渲染成红色（{@link ChatFormatting#RED}），其余文字保持默认颜色。
 * 日志输出前用 {@link #plain(String)} 去掉标记即可得到纯文本。
 */
public final class Text {
	private static final String OPEN = "<g>";
	private static final String CLOSE = "</g>";
	private static final String RED_OPEN = "<r>";
	private static final String RED_CLOSE = "</r>";

	private Text() {
	}

	/** 把一段文字包成高亮绿色片段（用于拼进 {@link #styled(String)} 的模板）。 */
	public static String green(String text) {
		return OPEN + text + CLOSE;
	}

	/** 把一段文字包成红色片段（用于已知物品缺失/物品名无法识别等提示）。 */
	public static String red(String text) {
		return RED_OPEN + text + RED_CLOSE;
	}

	/** 把模板解析成带样式的聊天组件。 */
	public static Component styled(String template) {
		MutableComponent result = Component.empty();
		int index = 0;
		while (index < template.length()) {
			int greenStart = template.indexOf(OPEN, index);
			int redStart = template.indexOf(RED_OPEN, index);
			int start;
			String close;
			ChatFormatting color;
			if (greenStart >= 0 && (redStart < 0 || greenStart < redStart)) {
				start = greenStart;
				close = CLOSE;
				color = ChatFormatting.GREEN;
			} else if (redStart >= 0) {
				start = redStart;
				close = RED_CLOSE;
				color = ChatFormatting.RED;
			} else {
				result.append(Component.literal(template.substring(index)));
				break;
			}
			if (start > index) {
				result.append(Component.literal(template.substring(index, start)));
			}
			int openLength = template.startsWith(OPEN, start) ? OPEN.length() : RED_OPEN.length();
			int end = template.indexOf(close, start + openLength);
			if (end < 0) {
				result.append(Component.literal(template.substring(start)));
				break;
			}
			result.append(Component.literal(template.substring(start + openLength, end)).withStyle(color));
			index = end + close.length();
		}
		return result;
	}

	/** 去掉模板标记后的纯文本（给控制台日志用）。 */
	public static String plain(String template) {
		return template.replace(OPEN, "").replace(CLOSE, "").replace(RED_OPEN, "").replace(RED_CLOSE, "");
	}
}
