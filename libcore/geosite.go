package libcore

import (
	"fmt"
	geosites "libcore/geosite"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

type geositeDB struct {
	reader *geosites.Reader
}

func openGeoSiteDB(path string) (*geositeDB, error) {
	r, _, err := geosites.Open(path)
	if err != nil {
		return nil, err
	}
	return &geositeDB{reader: r}, nil
}

func (g *geositeDB) Close() error {
	if g == nil || g.reader == nil {
		return nil
	}
	return g.reader.Close()
}

func (g *geositeDB) Rules(code string) ([]option.HeadlessRule, error) {
	sourceSet, err := g.reader.Read(code)
	if err != nil {
		return nil, fmt.Errorf("failed to read geosite code %s: %w", code, err)
	}
	return []option.HeadlessRule{
		{
			Type:           C.RuleTypeDefault,
			DefaultOptions: geosites.Compile(sourceSet),
		},
	}, nil
}
