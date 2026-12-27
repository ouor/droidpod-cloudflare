package main

import (
	_ "embed"
	"log"
)

//go:embed guides/guide.md
var guideResourceText string

// Keep migration examples out of the installed skill. Append them only
// to the guide that clients explicitly request through resources/read.
//
//go:embed guides/migration.md
var migrationResourceText string

//go:embed guides/phone.md
var phoneWorkflow string

//go:embed guides/browser.md
var browserWorkflow string

//go:embed guides/handoff-and-scripts.md
var handoffWorkflow string

//go:embed guides/ops.md
var opsWorkflow string

type mcpResource struct {
	URI         string
	Name        string
	Title       string
	Description string
	MimeType    string
	Text        string
}

// The resource name doubles as the help topic.
func workflowGuide(topic, title, description, text string) mcpResource {
	return mcpResource{
		URI: "droidpod://guide/" + topic, Name: "guide:" + topic,
		Title: title, Description: description, MimeType: "text/markdown", Text: text,
	}
}

var workflowGuides = []mcpResource{
	workflowGuide("phone", "Android Phone and Notifications", "Open apps, select controls, type, capture images and act on notifications.", phoneWorkflow),
	workflowGuide("browser", "Managed Browser", "Start and resume browser tasks, navigate tabs and act on snapshot refs.", browserWorkflow),
	workflowGuide("handoff-and-scripts", "Owner Handoff and Saved Scripts", "Invite the owner, verify return and manage shared TypeScript scripts.", handoffWorkflow),
	workflowGuide("ops", "Files, Updates and Connection Diagnostics", "Transfer Android files, update DroidPod and investigate connection failures.", opsWorkflow),
}

var mcpResources = append([]mcpResource{
	{
		URI:         "droidpod://guide",
		Name:        "guide",
		Title:       "DroidPod Usage Guide",
		Description: "Start with DroidPod 1.0, choose a workflow guide, run checked TypeScript and recover from uncertain outcomes.",
		MimeType:    "text/markdown",
		Text:        guideResourceText + "\n" + migrationResourceText,
	},
	{
		URI:         "droidpod://script-api",
		Name:        "script-api",
		Title:       "DroidPod Script API Reference",
		Description: "Checked TypeScript methods, defaults, recovery and examples for phone and browser.",
		MimeType:    "text/markdown",
	},
}, workflowGuides...)

func mcpResourceURIs() []string {
	out := make([]string, 0, len(mcpResources))
	for _, r := range mcpResources {
		out = append(out, r.URI)
	}
	return out
}

func mcpResourceList() []map[string]any {
	out := make([]map[string]any, 0, len(mcpResources))
	for _, r := range mcpResources {
		out = append(out, map[string]any{
			"uri":         r.URI,
			"name":        r.Name,
			"title":       r.Title,
			"description": r.Description,
			"mimeType":    r.MimeType,
		})
	}
	return out
}

func readMCPResource(id any, params map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	uri, ok := params["uri"].(string)
	if !ok || uri == "" {
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32602, "message": "Invalid params: uri must be a non-empty string"},
		}
	}
	for _, r := range mcpResources {
		if r.URI == uri {
			if r.Name == "script-api" {
				r.Text = scriptGuide("")
			}
			if hasCaller {
				log.Printf("[MCP] resources/read %s (client=%s)", r.URI, caller.ClientID)
			} else {
				log.Printf("[MCP] resources/read %s", r.URI)
			}
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"result": map[string]any{
					"contents": []map[string]any{{
						"uri":      r.URI,
						"mimeType": r.MimeType,
						"text":     r.Text,
					}},
				},
			}
		}
	}
	// Never log caller-chosen URI strings verbatim.
	if hasCaller {
		log.Printf("[MCP] resources/read (unknown) (client=%s)", caller.ClientID)
	} else {
		log.Printf("[MCP] resources/read (unknown)")
	}
	return map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"error":   map[string]any{"code": -32002, "message": "Resource not found"},
	}
}
