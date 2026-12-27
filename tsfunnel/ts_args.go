package main

import (
	"encoding/json"
	"errors"
	"maps"
	"slices"
	"strings"
)

// tsContract describes saved JSON arguments. No caller-supplied TypeScript
// fragments enter a declaration. A nil contract selects inline inference.
type tsContract map[string]tsField

type tsField struct {
	Type       string     `json:"type"` // string, number, boolean, null, array or object
	Optional   bool       `json:"optional,omitempty"`
	Properties tsContract `json:"properties,omitempty"`
	Items      *tsField   `json:"items,omitempty"`
}

var errTSArgs = errors.New("args must match the saved argument contract")
var errTSShape = errors.New("argument type is too large or deeply nested")

// Use the exact JSON value the VM will receive. Keys are JSON-quoted, sorted
// and types widened, so e.g. changing a URL does not invalidate a check.
func tsArgs(args map[string]any, contract tsContract) (shape, data string, err error) {
	if args == nil {
		args = map[string]any{}
	}
	raw, err := json.Marshal(args)
	if err != nil || len(raw) > maxScriptResultBytes {
		return "", "", errors.New("args must be a bounded JSON object")
	}
	var values map[string]any
	if json.Unmarshal(raw, &values) != nil {
		return "", "", errors.New("invalid JSON arguments")
	}
	var schema *tsField
	if contract != nil {
		schema = &tsField{Type: "object", Properties: contract}
	}
	// Even a one-digit array item needs two bytes with its separator.
	// Allow every node in a bounded JSON payload. The separate depth and
	// deduplicated shape limits still apply, as does this work bound when
	// expanding absent optional fields from a saved contract.
	budget := maxScriptResultBytes / 2
	shape, err = tsJSONType(values, schema, true, 0, &budget)
	if len(shape) > maxScriptCodeBytes {
		return "", "", errTSShape
	}
	return shape, string(raw), err
}

// present=false builds a declared type for an absent optional property or
// empty array. Even on a cache hit all supplied values must be validated.
func tsJSONType(value any, schema *tsField, present bool, depth int, budget *int) (string, error) {
	*budget--
	if depth > 32 || *budget < 0 {
		return "", errTSShape
	}
	kind := "null"
	switch value.(type) {
	case string:
		kind = "string"
	case float64:
		kind = "number"
	case bool:
		kind = "boolean"
	case []any:
		kind = "array"
	case map[string]any:
		kind = "object"
	}
	if schema != nil {
		if present && kind != schema.Type {
			return "", errTSArgs
		}
		kind = schema.Type
	}
	switch kind {
	case "string":
		if v, ok := value.(string); ok && schema == nil && len(v) <= 17 {
			if webRef.MatchString(v) {
				return "`@${number}`", nil
			}
			if pageLabel.MatchString(v) {
				return "`p${number}`", nil
			}
		}
		return kind, nil
	case "number", "boolean", "null":
		return kind, nil
	case "array":
		values, _ := value.([]any)
		types := map[string]bool{}
		var item *tsField
		if schema != nil {
			item = schema.Items
			if item == nil {
				return "", errTSArgs
			}
		}
		if len(values) == 0 {
			if item == nil {
				return "ReadonlyArray<unknown>", nil
			}
			t, err := tsJSONType(nil, item, false, depth+1, budget)
			if err != nil {
				return "", err
			}
			types[t] = true
		}
		unionBytes := 0
		for _, v := range values {
			t, err := tsJSONType(v, item, true, depth+1, budget)
			if err != nil {
				return "", err
			}
			if !types[t] {
				unionBytes += len(t) + 1
				if unionBytes > maxScriptCodeBytes {
					return "", errTSShape
				}
				types[t] = true
			}
		}
		return "ReadonlyArray<" + strings.Join(slices.Sorted(maps.Keys(types)), "|") + ">", nil
	case "object":
		values, _ := value.(map[string]any)
		keys := maps.Keys(values)
		if schema != nil {
			for k := range values {
				if _, ok := schema.Properties[k]; !ok {
					return "", errTSArgs
				}
			}
			keys = maps.Keys(schema.Properties)
		}
		var b strings.Builder
		b.WriteString("{")
		for _, k := range slices.Sorted(keys) {
			v, ok := values[k]
			var field *tsField
			if schema != nil {
				f := schema.Properties[k]
				if present && !ok && !f.Optional {
					return "", errTSArgs
				}
				field = &f
			}
			t, err := tsJSONType(v, field, ok, depth+1, budget)
			if err != nil {
				return "", err
			}
			name, _ := json.Marshal(k)
			b.WriteString("readonly ")
			b.Write(name)
			if field != nil && field.Optional {
				b.WriteByte('?')
			}
			b.WriteString(":" + t + ";")
			if b.Len() > maxScriptCodeBytes {
				return "", errTSShape
			}
		}
		return b.String() + "}", nil
	default:
		return "", errTSArgs
	}
}

// Keys are data, never TypeScript. The public schema uses a local recursive
// reference so nested fields are closed in exactly the same way as the root.
func contractSchema() map[string]any {
	ref := map[string]any{"$ref": "#/properties/args_schema/$defs/field"}
	obj := map[string]any{"type": "object", "additionalProperties": ref}
	field := schema([]string{"type"}, map[string]any{
		"type":     enumProp("", "string", "number", "boolean", "null", "object", "array"),
		"optional": prop("boolean", ""), "properties": obj, "items": ref,
	})
	field["allOf"] = []any{
		when(fieldIs("type", "array"), requires("items")).schema,
		when(requires("items"), fieldIs("type", "array")).schema,
		when(requires("properties"), fieldIs("type", "object")).schema,
	}
	return map[string]any{"type": "object", "additionalProperties": ref, "$defs": map[string]any{"field": field}}
}

func parseContract(raw any) (tsContract, error) {
	if raw == nil {
		return tsContract{}, nil
	}
	data, err := json.Marshal(raw)
	if err != nil || len(data) > maxScriptCodeBytes {
		return nil, errTSShape
	}
	fields, ok := raw.(map[string]any)
	if !ok {
		return nil, errTSArgs
	}
	var valid func(any, int) bool
	valid = func(value any, depth int) bool {
		m, ok := value.(map[string]any)
		if !ok || depth > 32 {
			return false
		}
		for k, v := range m {
			switch k {
			case "type":
			case "optional":
				if _, ok := v.(bool); !ok {
					return false
				}
			case "items":
				if m["type"] != "array" || !valid(v, depth+1) {
					return false
				}
			case "properties":
				children, ok := v.(map[string]any)
				if !ok || m["type"] != "object" {
					return false
				}
				for _, child := range children {
					if !valid(child, depth+1) {
						return false
					}
				}
			default:
				return false
			}
		}
		switch m["type"] {
		case "array":
			return m["items"] != nil
		case "object", "string", "boolean", "number", "null":
			return true
		}
		return false
	}
	for _, v := range fields {
		if !valid(v, 1) {
			return nil, errors.New("invalid args_schema field: use type, optional, object properties or array items")
		}
	}
	var c tsContract
	if json.Unmarshal(data, &c) != nil {
		return nil, errTSArgs
	}
	return c, nil
}
