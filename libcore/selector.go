package libcore

import (
	"context"

	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing/common/observable"
)

// watchSelectorChanges observes upstream group.Selector updates via urltest.HistoryStorage
// so both GUI and Clash API outbound selections trigger NB4AInterface.Selector_OnProxySelected
// without patching sing-box.
func watchSelectorChanges(ctx context.Context, history *urltest.HistoryStorage, selector *group.Selector) {
	if history == nil || selector == nil {
		return
	}
	sub := observable.NewSubscriber[struct{}](1)
	history.AddUpdateHook(sub)

	var lastTag string
	if cur := selector.Selected(""); cur != nil {
		lastTag = cur.Tag()
	}

	go func() {
		defer sub.Close()
		ch, done := sub.Subscription()
		for {
			select {
			case <-ctx.Done():
				return
			case <-done:
				return
			case _, ok := <-ch:
				if !ok {
					return
				}
				cur := selector.Selected("")
				if cur == nil {
					continue
				}
				tag := cur.Tag()
				if tag != "" && tag != lastTag {
					lastTag = tag
					if intfNB4A != nil {
						intfNB4A.Selector_OnProxySelected(selector.Tag(), tag)
					}
				}
			}
		}
	}()
}
