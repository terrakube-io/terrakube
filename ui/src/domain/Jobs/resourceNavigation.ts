// Plan rows are virtualized, so a resource row outside the visible window has no DOM node to scroll
// to. Each mounted plan view registers a locator here that can scroll its row list to an address,
// letting another component (such as PolicyChecksOutput) navigate to any resource in the plan.
type ResourceLocator = (address: string) => boolean;

const locators = new Set<ResourceLocator>();

export function registerResourceLocator(locator: ResourceLocator): () => void {
  locators.add(locator);
  return () => {
    locators.delete(locator);
  };
}

export function findResourceElement(address: string): HTMLElement | undefined {
  return (
    document.getElementById(`resource-${address}`) ??
    // Compare the attribute directly: for_each keys put quotes in the address,
    // which would break a CSS attribute selector.
    Array.from(document.querySelectorAll<HTMLElement>("[data-resource-address]")).find(
      (el) => el.getAttribute("data-resource-address") === address
    )
  );
}

const MAX_MOUNT_FRAMES = 10;

const highlight = (target: HTMLElement) => {
  target.scrollIntoView({ behavior: "smooth", block: "center" });
  target.classList.add("highlight-resource");
  setTimeout(() => target.classList.remove("highlight-resource"), 2000);
};

/**
 * Scrolls to and briefly highlights a resource's plan row. A row already in the DOM is handled
 * synchronously; one outside a plan's virtualized window is scrolled to first and highlighted once
 * it mounts. Resolves false when no mounted plan view contains the address.
 */
export function navigateToResource(address: string): Promise<boolean> {
  const mounted = findResourceElement(address);
  if (mounted) {
    highlight(mounted);
    return Promise.resolve(true);
  }
  return revealResource(address).then((target) => {
    if (target) {
      highlight(target);
    }
    return Boolean(target);
  });
}

/**
 * Resolves with the resource's row element, scrolling a virtualized plan view to it first when
 * needed. Resolves undefined when no mounted plan view contains the address.
 */
export function revealResource(address: string): Promise<HTMLElement | undefined> {
  const existing = findResourceElement(address);
  if (existing) {
    return Promise.resolve(existing);
  }
  let located = false;
  for (const locator of locators) {
    if (locator(address)) {
      located = true;
      break;
    }
  }
  if (!located) {
    return Promise.resolve(undefined);
  }
  return new Promise((resolve) => {
    let frames = 0;
    const poll = () => {
      const el = findResourceElement(address);
      if (el || ++frames >= MAX_MOUNT_FRAMES) {
        resolve(el);
      } else {
        requestAnimationFrame(poll);
      }
    };
    requestAnimationFrame(poll);
  });
}
