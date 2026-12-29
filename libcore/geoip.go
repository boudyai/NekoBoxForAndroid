package libcore

import (
	"fmt"
	"net"
	"strings"

	"github.com/oschwald/maxminddb-golang"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

type geoipCache struct {
	countryMap map[string][]string
}

// loadGeoIPCache scans geoip.db once and caches CIDR strings only for the requested
// lowercase country codes (or all codes when needed is nil), avoiding tens of megabytes
// of unused CIDR string allocations at VPN startup.
func loadGeoIPCache(path string, needed map[string]struct{}) (*geoipCache, error) {
	reader, err := maxminddb.Open(path)
	if err != nil {
		return nil, err
	}
	defer reader.Close()

	networks := reader.Networks(maxminddb.SkipAliasedNetworks)
	initialCap := 256
	if len(needed) > 0 {
		initialCap = len(needed)
	}
	countryMap := make(map[string][]string, initialCap)
	var (
		ipNet           *net.IPNet
		nextCountryCode string
	)
	for networks.Next() {
		ipNet, err = networks.Network(&nextCountryCode)
		if err != nil {
			return nil, fmt.Errorf("failed to get network: %w", err)
		}
		code := strings.ToLower(nextCountryCode)
		if len(needed) > 0 {
			if _, ok := needed[code]; !ok {
				continue
			}
		}
		countryMap[code] = append(countryMap[code], ipNet.String())
	}
	return &geoipCache{countryMap: countryMap}, nil
}

func (c *geoipCache) Rules(countryCode string) ([]option.HeadlessRule, error) {
	cidrs := c.countryMap[strings.ToLower(countryCode)]
	if len(cidrs) == 0 {
		return nil, fmt.Errorf("no networks found for country code: %s", countryCode)
	}
	return []option.HeadlessRule{
		{
			Type: C.RuleTypeDefault,
			DefaultOptions: option.DefaultHeadlessRule{
				IPCIDR: cidrs,
			},
		},
	}, nil
}
