package main

import (
	"net/netip"
	"net/url"
	"strconv"
	"strings"

	"golang.org/x/net/idna"
)

// Chromium accepts one to four IPv4 numbers. The last number occupies
// all remaining bytes. A numeric final label commits the parse to IPv4.
func browserIP(host string) (netip.Addr, bool) {
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.Unmap(), ip.Zone() == ""
	}
	if strings.Contains(host, ":") {
		return netip.Addr{}, false
	}
	parts := strings.Split(host, ".")
	last := parts[len(parts)-1]
	if strings.Trim(last, "0123456789") != "" && !(strings.HasPrefix(last, "0x") && strings.Trim(last[2:], "0123456789abcdef") == "") {
		return netip.Addr{}, true
	}
	if len(parts) > 4 {
		return netip.Addr{}, false
	}
	var n uint64
	for i, p := range parts {
		if p == "" {
			return netip.Addr{}, false
		}
		base, bits := 10, 8
		if i == len(parts)-1 {
			bits = 32 - i*8
		}
		if strings.HasPrefix(p, "0x") {
			base, p = 16, p[2:]
			if p == "" {
				p = "0"
			}
		} else if strings.HasPrefix(p, "0") {
			base = 8
		}
		v, err := strconv.ParseUint(p, base, bits)
		if err != nil {
			return netip.Addr{}, false
		}
		if i < len(parts)-1 {
			v <<= 24 - 8*i
		}
		n |= v
	}
	return netip.AddrFrom4([4]byte{byte(n >> 24), byte(n >> 16), byte(n >> 8), byte(n)}), true
}

// Use UTS-46 lookup mapping without the DNS-only bans on underscores
// and hyphens in positions 3 and 4. Still reject URL delimiters after mapping.
var webHostIDNA = idna.New(idna.MapForLookup(), idna.StrictDomainName(false), idna.CheckHyphens(false), idna.BidiRule())

func normalizedHost(host string) (string, bool) {
	if strings.Contains(host, ":") {
		ip, e := netip.ParseAddr(host)
		return ip.Unmap().String(), e == nil && ip.Zone() == ""
	}
	host, err := webHostIDNA.ToASCII(host)
	host = strings.TrimRight(strings.ToLower(host), ".")
	for _, c := range host {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.') {
			return "", false
		}
	}
	return host, err == nil && host != "" && !strings.Contains(host, "..") && !strings.HasPrefix(host, ".")
}

// Decode the authority once, before UTS-46 mapping, including ASCII
// escapes net/url refuses in a hostname. Never decode a path into a host.
func destinationHost(raw string) (string, bool) {
	raw = strings.NewReplacer("\t", "", "\r", "", "\n", "", "\\", "/").Replace(strings.TrimSpace(raw))
	switch {
	case strings.HasPrefix(strings.ToLower(raw), "https:"):
		raw = raw[6:]
	case strings.HasPrefix(strings.ToLower(raw), "http:"):
		raw = raw[5:]
	default:
		if scheme, rest, ok := strings.Cut(raw, "://"); ok && !strings.ContainsAny(scheme, "/?#") {
			raw = rest
		}
	}
	raw = strings.TrimLeft(raw, "/")
	if i := strings.IndexAny(raw, "/?#"); i >= 0 {
		raw = raw[:i]
	}
	if i := strings.LastIndexByte(raw, '@'); i >= 0 {
		raw = raw[i+1:]
	}
	decoded, err := url.PathUnescape(raw)
	if err != nil || strings.ContainsAny(decoded, "\\/?#@%") || strings.Count(raw, ":") != strings.Count(decoded, ":") {
		return "", false
	}
	u, err := url.Parse("https://" + decoded)
	if err != nil || u.Host == "" {
		return "", false
	}
	if port := u.Port(); port != "" {
		if _, err := strconv.ParseUint(port, 10, 16); err != nil {
			return "", false
		}
	}
	if strings.HasPrefix(u.Host, "[") != strings.Contains(u.Hostname(), ":") {
		return "", false
	}
	return normalizedHost(u.Hostname())
}

func (a *App) isSelfHostURL(raw string) bool {
	host, ok := destinationHost(raw)
	if !ok {
		// App links can use authorities (e.g. ports) that HTTP rejects.
		host, ok = normalizedHost(hostOnly(raw))
	}
	self, valid := normalizedHost(hostOnly(a.publicBase))
	return ok && valid && host == self
}

var (
	compatibleIPv4 = netip.MustParsePrefix("::/96")
	nat64IPv4      = netip.MustParsePrefix("64:ff9b::/96")
)

func blockedDestination(host string, ip netip.Addr) bool {
	if host == "localhost" || strings.HasSuffix(host, ".localhost") || host == "ip6-localhost" || host == "localhost.localdomain" {
		return true
	}
	// Unmap already handled IPv4-mapped IPv6. Check the embedded
	// destination of IPv4-compatible and well-known NAT64 literals too.
	if compatibleIPv4.Contains(ip) || nat64IPv4.Contains(ip) {
		b := ip.As16()
		ip = netip.AddrFrom4([4]byte(b[12:]))
	}
	return ip.Is4() && ip.As4()[0] == 0 || ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast()
}

func (a *App) checkDestination(raw string, managed bool) *phoneError {
	if a.isSelfHostURL(raw) {
		return &phoneError{outcomeNotSent, "protected_ui", "DroidPod's own pages are protected."}
	}
	lower := strings.ToLower(strings.TrimSpace(raw))
	web := strings.HasPrefix(lower, "https://") || strings.HasPrefix(lower, "http://")
	appLink := false
	if !web {
		if managed {
			return &phoneError{outcomeNotSent, "blocked_scheme", "Use an HTTP or HTTPS URL."}
		}
		// App-link authorities can be commands, not DNS names. Keep the
		// own-host check above and leave app-specific syntax to Android.
		if u, e := url.Parse(raw); e == nil && u.Scheme != "" && u.Scheme != "http" && u.Scheme != "https" &&
			(u.Host != "" || !strings.Contains(u.Scheme, ".") && u.Scheme != "localhost") {
			if u.Host == "" {
				return nil
			}
			appLink = true
		}
	}
	host, ok := destinationHost(raw)
	if !ok && appLink {
		host, _ = normalizedHost(hostOnly(raw))
	}
	ip, valid := browserIP(host)
	invalid := &phoneError{outcomeNotSent, "invalid_url", "Check the URL and host."}
	if !appLink && (!ok || !valid) || strings.ContainsAny(raw, "\\\t\n\r") {
		return invalid
	}
	if managed {
		authority := raw[strings.Index(raw, "://")+3:]
		if i := strings.IndexAny(authority, "/?#"); i >= 0 {
			authority = authority[:i]
		}
		if authority == "" || strings.Contains(authority, "@") || strings.TrimSpace(raw) != raw || strings.IndexFunc(raw, func(r rune) bool { return r < 0x20 || r == 0x7f }) >= 0 {
			return invalid
		}
	}
	if blockedDestination(host, ip) {
		return &phoneError{outcomeNotSent, "blocked_address", "Local destinations are unavailable."}
	}
	return nil
}
