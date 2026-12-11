package geosite

import "github.com/sagernet/sing-box/option"

type ItemType = uint8

const (
	RuleTypeDomain ItemType = iota
	RuleTypeDomainSuffix
	RuleTypeDomainKeyword
	RuleTypeDomainRegex
)

type Item struct {
	Type  ItemType
	Value string
}

func Compile(code []Item) option.DefaultHeadlessRule {
	var domainLength, domainSuffixLength, domainKeywordLength, domainRegexLength int
	for _, item := range code {
		switch item.Type {
		case RuleTypeDomain:
			domainLength++
		case RuleTypeDomainSuffix:
			domainSuffixLength++
		case RuleTypeDomainKeyword:
			domainKeywordLength++
		case RuleTypeDomainRegex:
			domainRegexLength++
		}
	}
	var rule option.DefaultHeadlessRule
	if domainLength > 0 {
		rule.Domain = make([]string, 0, domainLength)
	}
	if domainSuffixLength > 0 {
		rule.DomainSuffix = make([]string, 0, domainSuffixLength)
	}
	if domainKeywordLength > 0 {
		rule.DomainKeyword = make([]string, 0, domainKeywordLength)
	}
	if domainRegexLength > 0 {
		rule.DomainRegex = make([]string, 0, domainRegexLength)
	}
	for _, item := range code {
		switch item.Type {
		case RuleTypeDomain:
			rule.Domain = append(rule.Domain, item.Value)
		case RuleTypeDomainSuffix:
			rule.DomainSuffix = append(rule.DomainSuffix, item.Value)
		case RuleTypeDomainKeyword:
			rule.DomainKeyword = append(rule.DomainKeyword, item.Value)
		case RuleTypeDomainRegex:
			rule.DomainRegex = append(rule.DomainRegex, item.Value)
		}
	}
	return rule
}
