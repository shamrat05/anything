// Run inside the top-document cosmetic filter after applying site exceptions.
let notificationOverlayTimer = 0;
const inspectNotificationOverlays = () => {
    notificationOverlayTimer = 0;
    const frames = document.querySelectorAll('iframe[srcdoc]');
    for (let index = 0; index < Math.min(frames.length, 64); index++) {
        const frame = frames[index];
        const source = frame.getAttribute('srcdoc');
        if (!source || source.length > 65536) continue;
        const text = source.replace(/<[^>]*>/g, ' ');
        const asksForPermission = /\b(?:click|tap)\s+(?:on\s+)?(?:the\s+)?allow\b/i.test(text);
        const claimsVerification = /\b(?:not\s+a\s+robot|verify\s+(?:that\s+)?you\s+are\s+human)\b/i.test(text);
        if (!asksForPermission || !claimsVerification) continue;
        for (let box = frame, depth = 0; box && box !== document.body
                && box !== document.documentElement && depth < 6; box = box.parentElement, depth++) {
            const style = getComputedStyle(box);
            if (style.position !== 'fixed' || Number(style.zIndex) < 1000) continue;
            const bounds = box.getBoundingClientRect();
            if (bounds.width < innerWidth * .65 || bounds.height < innerHeight * .65) continue;
            box.style.setProperty('display', 'none', 'important');
            break;
        }
    }
};
const scheduleNotificationOverlayCheck = () => {
    if (!notificationOverlayTimer)
        notificationOverlayTimer = setTimeout(inspectNotificationOverlays, 80);
};
new MutationObserver(scheduleNotificationOverlayCheck).observe(document, {
    childList: true, subtree: true, attributes: true, attributeFilter: ['srcdoc'],
});
scheduleNotificationOverlayCheck();
