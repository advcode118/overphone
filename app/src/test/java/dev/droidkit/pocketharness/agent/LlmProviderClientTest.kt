package dev.droidkit.pocketharness.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmProviderClientTest {
    @Test
    fun `parses OpenAI tool calls and preserves argument values`() {
        val body = """
            {
              "choices": [
                {
                  "finish_reason": "tool_calls",
                  "message": {
                    "role": "assistant",
                    "content": null,
                    "tool_calls": [
                      {
                        "id": "call_123",
                        "type": "function",
                        "function": {
                          "name": "tap",
                          "arguments": "{\"x\":101,\"y\":202,\"displayId\":0}"
                        }
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val completion = LlmProviderClient.parseOpenAiResponse(body)

        assertEquals("", completion.text)
        assertEquals("tool_calls", completion.finishReason)
        assertEquals(1, completion.toolCalls.size)
        val call = completion.toolCalls.first()
        assertEquals("call_123", call.id)
        assertEquals("tap", call.name)
        assertEquals("101", call.arguments["x"])
        assertEquals("202", call.arguments["y"])
        assertEquals("0", call.arguments["displayId"])
    }

    @Test
    fun `parses Anthropic text and tool use blocks`() {
        val body = """
            {
              "stop_reason": "tool_use",
              "content": [
                {"type": "text", "text": "Opening the app."},
                {
                  "type": "tool_use",
                  "id": "toolu_1",
                  "name": "open_app",
                  "input": {"packageName": "com.ubercab"}
                }
              ]
            }
        """.trimIndent()

        val completion = LlmProviderClient.parseAnthropicResponse(body)

        assertEquals("Opening the app.", completion.text)
        assertEquals("tool_use", completion.finishReason)
        assertEquals(1, completion.toolCalls.size)
        assertEquals("toolu_1", completion.toolCalls.first().id)
        assertEquals("open_app", completion.toolCalls.first().name)
        assertEquals("com.ubercab", completion.toolCalls.first().arguments["packageName"])
    }

    @Test
    fun `parses Gemini text and function call parts`() {
        val body = """
            {
              "candidates": [
                {
                  "finishReason": "STOP",
                  "content": {
                    "role": "model",
                    "parts": [
                      {"text": "Checking the screen."},
                      {"functionCall": {"name": "read_screen", "args": {}}}
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val completion = LlmProviderClient.parseGeminiResponse(body)

        assertEquals("Checking the screen.", completion.text)
        assertEquals(1, completion.toolCalls.size)
        assertEquals("read_screen", completion.toolCalls.first().name)
        assertTrue(completion.toolCalls.first().id.startsWith("gemini_"))
    }
}
