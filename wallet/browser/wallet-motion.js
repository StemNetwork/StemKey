const reduced = matchMedia("(prefers-reduced-motion: reduce)");
const easing = "cubic-bezier(.16, 1, .3, 1)";

// Animate the live pane only. Rendering, focus, and wallet state never wait on an animation.
export function walletPageMotion(pane) {
    let active;

    function settle() {
        active?.cancel();
        active = null;
    }

    reduced.addEventListener("change", settle);

    return {
        settle,
        enterDetail() {
            settle();
            if (reduced.matches || !pane.animate) return;
            const animation = pane.animate([{ opacity: .92 }, { opacity: 1 }], { duration: 130, easing });
            active = animation;
            animation.onfinish = () => {
                if (active === animation) active = null;
            };
        },
    };
}
