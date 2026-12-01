package com.cardinal.agent.chat.adapter.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cardinal.agent.chat.domain.model.entity.ToolDefinition;
import com.cardinal.agent.chat.domain.port.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tool 第一实现：四则运算计算器（学习计划 3-1 的验证工具）。
 *
 * 为什么手写求值器而不是引 exp4j：本项目哲学是"手写看得见原理"（ADR-0006 手写 HTTP 同理），
 * 且验证点是"闲聊不触发、数学题触发"，递归下降 60 行足够。
 *
 * 位置说明：在 chat/adapter 下（不是 infra）——它是 chat 上下文的演示工具，
 * 与 OpenAiCompatChatClient 同层：都在"协议/外部能力"侧，可用 Jackson。
 */
public class CalculatorTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(CalculatorTool.class);
    private static final ObjectMapper json = new ObjectMapper();

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                "calculator",
                "四则运算计算器：精确计算包含 + - * / 和括号的数学表达式。需要数学计算时使用，不要自己心算。",
                "{\"type\":\"object\","
                        + "\"properties\":{"
                        + "\"expression\":{\"type\":\"string\",\"description\":\"数学表达式，如 12*(3+4)、100/8\"}"
                        + "},"
                        + "\"required\":[\"expression\"]}");
    }

    @Override
    public String execute(String argumentsJson) {
        try {
            JsonNode root = json.readTree(argumentsJson);
            String expression = root.path("expression").asText("");
            if (expression.isBlank()) {
                return "缺少 expression 参数";
            }
            log.info("[tool] calculator 计算: {}", expression);
            double value = new Parser(expression.replaceAll("\\s+", "")).parse();
            // 整数结果去掉 .0（模型表述更自然：回 "84" 而不是 "84.0"）
            String result = value == Math.rint(value) && !Double.isInfinite(value)
                    ? String.valueOf((long) value)
                    : String.valueOf(value);
            log.info("[tool] calculator 结果: {}", result);
            return result;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "参数不是合法 JSON: " + e.getOriginalMessage();
        } catch (ArithmeticException e) {
            return "计算失败: " + e.getMessage();
        } catch (IllegalArgumentException e) {
            return "表达式无法解析: " + e.getMessage();
        }
    }

    /**
     * 递归下降求值器（运算符优先级编码在文法层级里）：
     * expr   = term (('+' | '-') term)*      —— 加减最低
     * term   = factor (('*' | '/') factor)*  —— 乘除次之
     * factor = 数字 | '(' expr ')' | '-' factor | '+' factor
     */
    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) {
            this.s = s;
        }

        double parse() {
            double v = expr();
            if (i < s.length()) {
                throw new IllegalArgumentException("位置 " + i + " 有多余字符 '" + s.charAt(i) + "'");
            }
            return v;
        }

        private double expr() {
            double v = term();
            while (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                char op = s.charAt(i++);
                double r = term();
                v = op == '+' ? v + r : v - r;
            }
            return v;
        }

        private double term() {
            double v = factor();
            while (i < s.length() && (s.charAt(i) == '*' || s.charAt(i) == '/')) {
                char op = s.charAt(i++);
                double r = factor();
                if (op == '/') {
                    if (r == 0) {
                        throw new ArithmeticException("除数为 0");
                    }
                    v /= r;
                } else {
                    v *= r;
                }
            }
            return v;
        }

        private double factor() {
            if (i >= s.length()) {
                throw new IllegalArgumentException("表达式意外结束");
            }
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                double v = expr();
                if (i >= s.length() || s.charAt(i) != ')') {
                    throw new IllegalArgumentException("缺少右括号");
                }
                i++;
                return v;
            }
            if (c == '-') {
                i++;
                return -factor();
            }
            if (c == '+') {
                i++;
                return factor();
            }
            int start = i;
            while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) {
                i++;
            }
            if (start == i) {
                throw new IllegalArgumentException("位置 " + i + " 不是数字: '" + s.charAt(i) + "'");
            }
            return Double.parseDouble(s.substring(start, i));
        }
    }
}
