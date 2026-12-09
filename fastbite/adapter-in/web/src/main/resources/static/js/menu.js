// FastFood Application JavaScript
// Application state
let cart = [];
let currentCustomization = {};
let guestCartBarTimer = null;
let lastGuestCartAnnouncement = '';
let guestCartTotalSeq = 0;
let lastServerGuestTotal = null;
const addButtonTimers = new WeakMap();

function isMobileViewport() {
    return window.matchMedia('(max-width: 991.98px)').matches;
}

function calculateGuestCartTotal() {
    return cart.reduce((sum, item) => {
        const custSum = (item.customizations || []).reduce((cSum, c) => cSum + (parseFloat(c.price) || 0), 0);
        return sum + ((parseFloat(item.price) || 0) + custSum) * (item.quantity || 1);
    }, 0);
}

function updateMobileCartBarVisibility() {
    const wrap = document.getElementById('floatingCartBarWrap');
    if (!wrap) return;
    const totalItems = cart.reduce((sum, item) => sum + item.quantity, 0);
    const cartSection = document.getElementById('cartSection');
    const confirmationSection = document.getElementById('confirmationSection');
    const onMenu = (!cartSection || cartSection.hidden) && (!confirmationSection || confirmationSection.hidden);
    wrap.hidden = totalItems === 0 || !onMenu;
    if (totalItems === 0) {
        const bar = document.getElementById('floatingCartBtn');
        if (guestCartBarTimer) {
            clearTimeout(guestCartBarTimer);
            guestCartBarTimer = null;
        }
        if (bar) bar.classList.remove('is-confirming');
    }
}

function showMobileCartConfirmation(productName) {
    const bar = document.getElementById('floatingCartBtn');
    const confirmEl = document.getElementById('floatingCartConfirm');
    const liveEl = document.getElementById('floatingCartLive');
    const dict = document.getElementById('dictionary')?.dataset || {};
    const msg = (dict.mobileCartAdded || '✓ {0} added').replace('{0}', productName);

    if (confirmEl) confirmEl.textContent = msg;
    if (liveEl) {
        const nextText = msg === lastGuestCartAnnouncement ? `${msg}\u00A0` : msg;
        lastGuestCartAnnouncement = nextText;
        liveEl.textContent = nextText;
    }
    if (!bar) return;

    bar.classList.remove('is-confirming');
    void bar.offsetWidth;
    bar.classList.add('is-confirming');
    if (guestCartBarTimer) {
        clearTimeout(guestCartBarTimer);
    }
    guestCartBarTimer = setTimeout(() => {
        bar.classList.remove('is-confirming');
        guestCartBarTimer = null;
    }, 1500);
}

function flashAddButton(itemId) {
    const btn = document.getElementById(`add-${itemId}-to-cart`);
    if (!btn || btn.disabled) return;
    const labelSpan = btn.querySelector('span');
    if (!labelSpan) return;

    if (!btn.dataset.originalLabel) {
        btn.dataset.originalLabel = labelSpan.textContent;
    }
    const dict = document.getElementById('dictionary')?.dataset || {};
    labelSpan.textContent = dict.mobileCartButtonAdded || '✓ Added';
    btn.classList.add('is-added');

    const prevTimer = addButtonTimers.get(btn);
    if (prevTimer) clearTimeout(prevTimer);
    const timer = setTimeout(() => {
        labelSpan.textContent = btn.dataset.originalLabel || labelSpan.textContent;
        btn.classList.remove('is-added');
        addButtonTimers.delete(btn);
    }, 1500);
    addButtonTimers.set(btn, timer);
}

function syncGuestCartTotalFromServer() {
    if (cart.length === 0) {
        lastServerGuestTotal = null;
        return;
    }
    const seq = ++guestCartTotalSeq;
    const baseUrl = getCartUrl();
    const url = activeCouponCode ? `${baseUrl}?couponCode=${encodeURIComponent(activeCouponCode)}` : baseUrl;
    fetch(url, {
        method: 'POST',
        headers: {
            'Content-Type': 'application/json',
            'X-CSRF-TOKEN': document.querySelector('meta[name="_csrf"]')?.content
        },
        body: JSON.stringify(cart)
    })
        .then(res => {
            if (!res.ok || seq !== guestCartTotalSeq) return;
            const totalHeader = res.headers.get('X-Cart-Total');
            if (totalHeader != null) {
                lastServerGuestTotal = parseFloat(totalHeader);
                const totalEl = document.getElementById('floatingCartTotal');
                if (totalEl && Number.isFinite(lastServerGuestTotal)) {
                    totalEl.textContent = formatPrice(lastServerGuestTotal);
                }
            }
        })
        .catch(() => {});
}
function getApiSaveCartUrl() { return getTenantPrefix() + '/api/create-order'; }
function getCartUrl() { return getTenantPrefix() + '/api/calculate-cart'; }
function getConfirmationUrl() { return getTenantPrefix() + '/api/calculate-confirmation'; }
function getOrderConfirmationUrl() { return getTenantPrefix() + '/order-confirmation'; }
function getToastUrl() { return getTenantPrefix() + '/api/toast'; }

function getTenantPrefix() {
    const path = window.location.pathname;
    const segments = path.split('/');
    if (segments.length > 1) {
        const firstSegment = segments[1];
        const reserved = ["signup", "login", "css", "js", "images", "webjars", "stripe", "error", "favicon.ico", "actuator", "api", "counter", "backoffice", "dashboard", "logout", "menu", "select-payment", "order-confirmation", ".well-known", "appspecific"];
        if (firstSegment && !reserved.includes(firstSegment)) {
            return '/' + firstSegment;
        }
    }
    return '';
}

// Initialize the app
document.addEventListener('DOMContentLoaded', function () {
    handleAddEventListener();
    updateCartDisplay();
});

// Prices in the page's language, as the server prints them: "1,80 €" on a Spanish page
const priceFormat = new Intl.NumberFormat(document.documentElement.lang || 'es', { style: 'currency', currency: 'EUR' });
function formatPrice(price) {
    return priceFormat.format(parseFloat(price) || 0);
}

// Render menu items
function handleAddEventListener() {
    // Navbar
    document.getElementById('navBarCheckoutBtn').addEventListener('click', toggleCart);
    document.getElementById('floatingCartBtn')?.addEventListener('click', toggleCart);

    // Combos Tab
    const tabs = document.getElementById('menuTabs').dataset.availableTabs?.split(',').filter(Boolean) || [];
    tabs.forEach(tab => addListenerToMenuCategory(tab));
    addCategoryTabs();

    // Customization Modal
    addEventListenerToCustomizationModel();
}

function addEventListenerToCustomizationModel() {
    const parent = document.getElementById('customizations');
    const buttons = parent.querySelectorAll('button');

    buttons.forEach(button => {
        // minus
        const minusSuffix = '-minus';
        if (button.id?.endsWith(minusSuffix)) {
            button.addEventListener("click", function () {
                const displayId = button.id.replace(minusSuffix, '');
                changeQuantityToggle(displayId, -1);
            });
        }

        // plus
        const plusSuffix = '-plus';
        if (button.id?.endsWith(plusSuffix)) {
            button.addEventListener("click", function () {
                const displayId = button.id.replace(plusSuffix, '');
                changeQuantityToggle(displayId, 1);
            });
        }
    });

    document.getElementById('customizationCancelBtn').addEventListener('click', closeCustomizationModal);
    document.getElementById('customizationSubmitBtn').addEventListener('click', addCustomizedItem);
}

// Category tabs: desktop (>= 992 px) shows one panel at a time; mobile (< 992 px) shows all
// sections in a continuous scroll with a sticky chip bar, scroll-spy, and jump-to-section.
function addCategoryTabs() {
    const tabsList = document.getElementById('menuTabs');
    const tabButtons = Array.from(document.querySelectorAll('#menuTabs [role="tab"]'));
    if (!tabsList || !tabButtons.length) return;

    const mobileQuery = window.matchMedia('(max-width: 991.98px)');
    const prefersReducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const panels = tabButtons
        .map(button => ({ button, panel: document.getElementById(button.dataset.tabTarget) }))
        .filter(entry => entry.panel);

    let activeButton = tabButtons.find(b => b.classList.contains('active')) || tabButtons[0];
    let suppressSpyUntil = 0;

    const setActiveChip = (button, scrollIntoView) => {
        if (!button) return;
        const changed = activeButton !== button;
        activeButton = button;
        tabButtons.forEach(other => {
            const on = other === button;
            other.classList.toggle('active', on);
            other.setAttribute('aria-selected', String(on));
            if (on) {
                other.setAttribute('aria-current', 'true');
            } else {
                other.removeAttribute('aria-current');
            }
            other.tabIndex = on ? 0 : -1;
            if (!mobileQuery.matches) {
                const panel = document.getElementById(other.dataset.tabTarget);
                if (panel) panel.hidden = !on;
            }
        });
        if (scrollIntoView && mobileQuery.matches && changed) {
            button.scrollIntoView({
                inline: 'nearest',
                block: 'nearest',
                behavior: prefersReducedMotion() ? 'auto' : 'smooth'
            });
        }
    };

    const stickyBottom = () => {
        const rect = tabsList.getBoundingClientRect();
        return Math.max(0, rect.bottom);
    };

    const select = button => {
        if (mobileQuery.matches) {
            const target = document.getElementById(button.dataset.tabTarget);
            setActiveChip(button, true);
            if (target) {
                const behavior = prefersReducedMotion() ? 'auto' : 'smooth';
                const top = Math.max(0, target.getBoundingClientRect().top + window.scrollY - stickyBottom() - 8);
                suppressSpyUntil = Date.now() + (behavior === 'smooth' ? 500 : 100);
                window.scrollTo({ top, behavior });
            }
            return;
        }
        setActiveChip(button, false);
    };

    tabButtons.forEach((button, index) => {
        button.addEventListener('click', () => select(button));
        button.addEventListener('keydown', event => {
            const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[event.key];
            if (!step) return;
            event.preventDefault();
            const next = tabButtons[(index + step + tabButtons.length) % tabButtons.length];
            select(next);
            next.focus();
        });
    });

    // Scroll-spy on mobile: highlight the section currently under the sticky category bar
    let spyQueued = false;
    const updateScrollSpy = () => {
        spyQueued = false;
        if (!mobileQuery.matches || Date.now() < suppressSpyUntil) return;
        const threshold = stickyBottom() + 24;
        let current = panels[0];
        for (const entry of panels) {
            if (entry.panel.getBoundingClientRect().top <= threshold) {
                current = entry;
            } else {
                break;
            }
        }
        if (current) setActiveChip(current.button, true);
    };

    const scheduleSpy = () => {
        if (spyQueued || !mobileQuery.matches) return;
        spyQueued = true;
        window.requestAnimationFrame(updateScrollSpy);
    };

    window.addEventListener('scroll', scheduleSpy, { passive: true });
    mobileQuery.addEventListener('change', () => {
        if (!mobileQuery.matches) {
            setActiveChip(activeButton || tabButtons[0], false);
        } else {
            updateScrollSpy();
        }
    });
}

function addListenerToMenuCategory(category) {
    const parent = document.getElementById(category);
    // buttons
    const buttons = parent.querySelectorAll('button');

    buttons.forEach(button => {
        // minus
        const minusSuffix = '-minus';
        if (button.id?.endsWith(minusSuffix)) {
            button.addEventListener("click", function () {
                const displayId = button.id.replace(minusSuffix, '');
                changeQuantityNoLessThanOne(displayId, -1);
            });
        }

        // plus
        const plusSuffix = '-plus';
        if (button.id?.endsWith(plusSuffix)) {
            button.addEventListener("click", function () {
                const displayId = button.id.replace(plusSuffix, '');
                changeQuantityNoLessThanOne(displayId, 1);
            });
        }

        // to-cart
        const toCartSuffix = '-to-cart';
        if (button.id?.endsWith(toCartSuffix)) {
            button.addEventListener("click", function () {
                const productId = button.id.replace(/^add-/, '').replace(new RegExp(toCartSuffix + '$'), '');
                customizeItem(productId, category);
            });
        }
    });
}

// Quantity control
function changeQuantityToggle(itemId, change) {
    const qtyElement = document.getElementById(itemId);
    let currentQty = parseInt(qtyElement.textContent);
    const newQty = Math.min(1, Math.max(0, currentQty + change));
    qtyElement.textContent = newQty;
    const hiddenInput = document.getElementById(itemId.replace('qty-', ''));
    if (hiddenInput) {
        hiddenInput.value = newQty;
    }
    const minusButton = document.getElementById(itemId + '-minus');
    const plusButton = document.getElementById(itemId + '-plus');
    if (minusButton) minusButton.disabled = (newQty === 0);
    if (plusButton) plusButton.disabled = (newQty >= 1);
}

// Quantity control no less than one
function changeQuantityNoLessThanOne(itemId, change) {
    const qtyElement = document.getElementById(itemId);
    let currentQty = parseInt(qtyElement.textContent);
    const newQty = Math.max(1, currentQty + change);
    qtyElement.textContent = newQty;
}

// Quantity control no less than zero
function changeQuantityNoLessThanZero(itemId, change) {
    const qtyElement = document.getElementById(itemId);
    let currentQty = parseInt(qtyElement.textContent);
    const newQty = Math.max(0, currentQty + change);
    qtyElement.textContent = newQty;
}

// Quantity control set no less than zero
function changeQuantitySetNoLessThanZero(itemId, change) {
    const qtyElement = document.getElementById(itemId);
    qtyElement.textContent = Math.max(0, change);;
}

// Customize item
function customizeItem(itemId, category) {
    const quantity = parseInt(document.getElementById(`qty-${itemId}`).textContent);
    const defaults = getDefaultCustomizations(itemId);

    addToCart(itemId, quantity, defaults);

    // Reset quantity to 1
    document.getElementById(`qty-${itemId}`).textContent = '1';
}

function getDefaultCustomizations(itemId) {
    const customizationsMap = new Map();
    const itemElement = document.getElementById(itemId);
    const allowedCustomizationIds = itemElement?.dataset.customizations?.split(',').filter(Boolean) || [];

    allowedCustomizationIds.forEach(customizationId => {
        const parent = document.getElementById(customizationId);
        if (!parent) return;

        // Radios and Checkboxes
        const inputs = parent.querySelectorAll('input[type="radio"], input[type="checkbox"]');
        inputs.forEach(input => {
            if (input.dataset.selectedByDefault === 'true' && !customizationsMap.has(input.id)) {
                customizationsMap.set(input.id, {
                    id: input.id,
                    name: input.value,
                    price: parseFloat(input.dataset.price),
                    quantity: 1
                });
            }
        });

        // Ingredients (Hidden inputs with quantity control):
        // Untouched defaults are omitted from customizations, so nothing is added here.
    });
    return Array.from(customizationsMap.values());
}

// Show customization modal
function showCustomizationModal(itemId, customizations = []) {
    // clear the options
    const modalElement = document.getElementById('customizationsModal');
    if (!modalElement) return;
    const rawAvailable = modalElement.dataset.availableCustomizations || '';
    const customizationsModal = rawAvailable.split(',').filter(Boolean);
    customizationsModal.forEach(option => {
        const parent = document.getElementById(option);
        if (!parent) return;
        parent.hidden = true;
        // Reset radio buttons
        const radios = parent.querySelectorAll('input[type="radio"]');
        radios.forEach(radio => {
            radio.checked = radio.defaultChecked;
            if (radio.dataset.selectedByDefault === 'true') {
                radio.checked = true;
            }
        });

        // Reset checkboxes
        const checkboxes = parent.querySelectorAll('input[type="checkbox"]');
        checkboxes.forEach(checkbox => {
            checkbox.checked = checkbox.defaultChecked;
            if (checkbox.dataset.selectedByDefault === 'true') {
                checkbox.checked = true;
            }
        });

        // Reset Ingredients
        const buttons = parent.querySelectorAll('button');
        buttons.forEach(button => {
            // minus
            const minusSuffix = '-minus';
            if (button.id?.endsWith(minusSuffix)) {
                const displayId = button.id.replace(minusSuffix, '');
                const input = document.getElementById(displayId.replace('qty-', ''));
                const defaultValue = parseInt(input?.dataset.defaultValue || "0");
                const initialQty = defaultValue >= 1 ? 1 : 0;
                changeQuantitySetNoLessThanZero(displayId, initialQty);
                if (input) {
                    input.value = initialQty.toString();
                }
                button.disabled = (initialQty === 0);
                const plusBtn = document.getElementById(displayId + '-plus');
                if (plusBtn) {
                    plusBtn.disabled = (initialQty >= 1);
                }
            }
        });
    });

    // display the desired options
    customizationsModal.forEach(option => {
        let currentCustomizationElement = document.getElementById(option);
        if (currentCustomizationElement && (customizations || []).includes(option)) {
            currentCustomizationElement.hidden = false;
        }
    });

    const itemElement = document.getElementById(itemId);
    if (!itemElement) return;
    const productName = itemElement.dataset.name || '';
    const image = itemElement.dataset.image || '';
    const modalImg = document.getElementById('modalProductImage');
    if (modalImg) {
        modalImg.src = image;
        modalImg.alt = productName;
    }

    const modalTitle = document.querySelector('#customizationsModal .dialog-title');
    if (modalTitle) {
        modalTitle.textContent = (modalTitle.dataset.title || '{0}').replace('{0}', productName);
    }

    // Update submit button text
    const submitBtn = document.getElementById('customizationSubmitBtn');
    const dictionary = document.getElementById('dictionary');
    if (submitBtn && dictionary) {
        if (currentCustomization && currentCustomization.editId) {
            submitBtn.textContent = dictionary.dataset.buttonUpdateItem || 'Update Item';
        } else {
            submitBtn.textContent = dictionary.dataset.buttonAddToCart || 'Add to Cart';
        }
    }

    window.FastBiteDialogs.open(modalElement, document.activeElement);
}

// Edit item in cart
function editCartItem(cartItemId) {
    const cartItem = cart.find(item => item.id === cartItemId);
    if (!cartItem) return;

    const itemElement = document.getElementById(cartItem.itemId);
    const customizations = itemElement?.dataset.customizations?.split(',').filter(Boolean) || [];

    currentCustomization = {
        itemId: cartItem.itemId,
        quantity: cartItem.quantity,
        editId: cartItem.id,
        customizations: cartItem.customizations
    };

    showCustomizationModal(cartItem.itemId, customizations);

    // Pre-select current choices in modal
    setTimeout(() => {
        cartItem.customizations.forEach(c => {
            const input = document.getElementById(c.id);
            if (input) {
                if (input.type === 'radio' || input.type === 'checkbox') {
                    input.checked = true;
                } else if (input.type === 'hidden') {
                    // This is an ingredient toggle (value 0 means without, 1 means with/added)
                    if (c.quantity === 0) {
                        changeQuantitySetNoLessThanZero('qty-' + c.id, 0);
                        const minusButton = document.getElementById('qty-' + c.id + '-minus');
                        const plusButton = document.getElementById('qty-' + c.id + '-plus');
                        if (minusButton) minusButton.disabled = true;
                        if (plusButton) plusButton.disabled = false;
                        input.value = "0";
                    } else if (c.quantity === 1) {
                        changeQuantitySetNoLessThanZero('qty-' + c.id, 1);
                        const minusButton = document.getElementById('qty-' + c.id + '-minus');
                        const plusButton = document.getElementById('qty-' + c.id + '-plus');
                        if (minusButton) minusButton.disabled = false;
                        if (plusButton) plusButton.disabled = true;
                        input.value = "1";
                    }
                }
            }
        });
    }, 100);
}

// Add customized item to cart
function addCustomizedItem() {
    const customizationsMap = new Map();
    
    // Get visible customization groups
    const visibleGroups = Array.from(document.querySelectorAll('#customizations > fieldset'))
        .filter(group => !group.hidden);

    visibleGroups.forEach(group => {
        // Radios and Checkboxes
        const inputs = group.querySelectorAll('input[type="checkbox"]:checked, input[type="radio"]:checked');
        inputs.forEach(input => {
            if (!customizationsMap.has(input.id)) {
                customizationsMap.set(input.id, {
                    id: input.id,
                    name: input.value,
                    price: parseFloat(input.dataset.price),
                    quantity: 1
                });
            }
        });

        // Ingredients (Hidden inputs)
        const ingredients = group.querySelectorAll('input[type="hidden"]');
        ingredients.forEach(input => {
            const defaultValue = parseInt(input.dataset.defaultValue || "0");
            const currentQty = parseInt(input.value || "0");
            if (defaultValue >= 1 && currentQty === 0 && !customizationsMap.has(input.id)) {
                customizationsMap.set(input.id, {
                    id: input.id,
                    name: input.dataset.no + ' ' + input.dataset.name,
                    price: 0,
                    quantity: 0
                });
            } else if (defaultValue === 0 && currentQty === 1 && !customizationsMap.has(input.id)) {
                customizationsMap.set(input.id, {
                    id: input.id,
                    name: input.dataset.name,
                    price: parseFloat(input.dataset.price) || 0,
                    quantity: 1
                });
            }
        });
    });

    const customizations = Array.from(customizationsMap.values());
    addToCart(currentCustomization.itemId, currentCustomization.quantity, customizations);

    closeCustomizationModal();

    // Reset quantity to 1
    document.getElementById(`qty-${currentCustomization.itemId}`).textContent = '1';
}

// Close the dialog: focus goes back to what opened it
function closeCustomizationModal() {
    window.FastBiteDialogs.close(document.getElementById('customizationsModal'));
}

// Add item to cart
function addToCart(itemId, quantity, customizations) {
    const name = document.getElementById(itemId).dataset.name;
    const description = document.getElementById(itemId).dataset.description;
    const image = document.getElementById(itemId).dataset.image;
    const productPrice = Number.parseFloat(document.getElementById(itemId).dataset.price);

    if (currentCustomization.editId) {
        const cartItem = cart.find(item => item.id === currentCustomization.editId);
        if (cartItem) {
            cartItem.quantity = quantity;
            cartItem.customizations = customizations;
            updateCartDisplay();
            const msg = (document.getElementById('dictionary').dataset.itemUpdated || '{0} updated!').replace('{0}', name);
            showToast(msg);
            currentCustomization = {};
            return;
        }
    }

    const cartItem = {
        id: `${itemId}-${Date.now()}`,
        itemId: itemId,
        name: name,
        description: description,
        image: image,
        quantity: quantity,
        customizations: customizations,
        price: productPrice
    };

    cart.push(cartItem);
    updateCartDisplay();
    if (isMobileViewport()) {
        showMobileCartConfirmation(name);
        flashAddButton(itemId);
    } else {
        const msg = (document.getElementById('dictionary').dataset.itemAdded || '{0} added to cart!').replace('{0}', name);
        showToast(msg);
    }
    currentCustomization = {};
}

// Update cart display
function updateCartDisplay() {
    const cartCount = document.getElementById('cartCount');
    const totalItems = cart.reduce((sum, item) => sum + item.quantity, 0);
    cartCount.textContent = totalItems;
    const cartSection = document.getElementById('cartSection');
    if (!cartSection.hidden) {
        loadCartData()
    }

    // Update mobile bottom cart bar
    const floatingCount = document.getElementById('floatingCartCount');
    const floatingTotal = document.getElementById('floatingCartTotal');
    if (floatingCount) {
        floatingCount.textContent = String(totalItems);
    }
    if (floatingTotal) {
        floatingTotal.textContent = formatPrice(calculateGuestCartTotal());
    }
    updateMobileCartBarVisibility();
    if (totalItems > 0 && cartSection.hidden) {
        syncGuestCartTotalFromServer();
    }
}

// Update cart item quantity
function updateCartItemQuantity(cartItemId, change) {
    const cartItem = cart.find(item => item.id === cartItemId);
    if (cartItem) {
        cartItem.quantity = Math.max(1, cartItem.quantity + change);
        updateCartDisplay();
    }
}

// Remove item from cart
function removeFromCart(cartItemId) {
    cart = cart.filter(item => item.id !== cartItemId);
    updateCartDisplay();
    showToast(document.getElementById('dictionary').dataset.itemRemoved || 'Item removed from cart');
}

// Toggle cart view
function toggleCart() {
    const menuSection = document.getElementById('menuSection');
    const cartSection = document.getElementById('cartSection');

    if (cartSection.hidden) {
        loadCartData()
        menuSection.hidden = true;
        cartSection.hidden = false;
        updateStep(2);
    } else {
        cartSection.hidden = true;
        menuSection.hidden = false;
        cartSection.innerHTML = '';
        updateStep(1);
    }
    updateMobileCartBarVisibility();
}

let activeCouponCode = null;

function applyCoupon() {
    const code = document.getElementById('couponCode')?.value?.trim();
    if (code) {
        activeCouponCode = code;
    } else {
        activeCouponCode = null;
    }
    loadCartData();
}

function loadCartData() {
    const baseUrl = getCartUrl();
    const url = activeCouponCode ? `${baseUrl}?couponCode=${encodeURIComponent(activeCouponCode)}` : baseUrl;
    fetch(url, {
        method: 'POST',
        headers: {
            'Content-Type': 'application/json',
            'X-CSRF-TOKEN': document.querySelector('meta[name="_csrf"]')?.content
        },
        body: JSON.stringify(cart)
    })
        .then(response => response.text().then(text => {
            if (!response.ok) throw new Error(text);
            const totalHeader = response.headers.get('X-Cart-Total');
            if (totalHeader != null) {
                const parsed = parseFloat(totalHeader);
                if (Number.isFinite(parsed)) {
                    lastServerGuestTotal = parsed;
                    const totalEl = document.getElementById('floatingCartTotal');
                    if (totalEl) totalEl.textContent = formatPrice(parsed);
                }
            }
            return text;
        }))
        .then(html => {
            cartSection.innerHTML = html;
            disableNonCustomizableEditButtons();
        })
        .catch(error => showToast(error.message));
}

function proceedToCheckout() {
    const baseUrl = getConfirmationUrl();
    const url = activeCouponCode ? `${baseUrl}?couponCode=${encodeURIComponent(activeCouponCode)}` : baseUrl;
    loadFragments(url).then(html => {
        const confirmationSection = document.getElementById('confirmationSection');
        confirmationSection.innerHTML = html;
        document.getElementById('cartSection').hidden = true;
        confirmationSection.hidden = false;
        updateStep(3);
        updateMobileCartBarVisibility();
    }).catch(error => showToast(error.message));
}

// How the order is served, as the server decided it: at the table the QR code named, or takeaway
function selectedServiceType() {
    const serviceType = document.querySelector('input[name="serviceType"]');
    return serviceType ? serviceType.value : 'TAKEAWAY';
}

function disableNonCustomizableEditButtons() {
    const editButtons = document.querySelectorAll('.edit-cart-button');
    editButtons.forEach(button => {
        const productId = button.dataset.productId;
        const productMetadata = document.getElementById(productId);
        if (productMetadata) {
            const customizations = productMetadata.dataset.customizations;
            if (!customizations || customizations.trim() === '') {
                button.disabled = true;
            }
        }
    });
}

// Back to menu
function backToMenu() {
    document.getElementById('cartSection').hidden = true;
    document.getElementById('menuSection').hidden = false;
    updateStep(1);
    updateMobileCartBarVisibility();
}

// Back to cart
function backToCart() {
    const confirmationSection = document.getElementById('confirmationSection');
    confirmationSection.hidden = true;
    document.getElementById('cartSection').hidden = false;
    updateStep(2);
    confirmationSection.innerHTML = '';
    updateMobileCartBarVisibility();
}

// Submit order
function submitOrder() {
    const customerNameInput = document.getElementById('customerName');
    const customerName = customerNameInput ? customerNameInput.value.trim() : '';
    const paymentMethodEl = document.querySelector('input[name="paymentMethod"]:checked');
    // Takeaway has no choice: it is paid online
    const paymentMethod = selectedServiceType() === 'DINE_IN' && paymentMethodEl ? paymentMethodEl.value : 'online';
    const messages = document.getElementById('orderDetails')?.dataset || {};

    if (!customerName) {
        showToast(messages.messageName);
        if (customerNameInput) customerNameInput.focus();
        return;
    }

    const payload = {
        items: cart,
        customerName: customerName,
        paymentMethod: paymentMethod
    };

    // Show loading state
    const submitBtn = document.getElementById('submitOrderBtn');
    if (submitBtn) {
        submitBtn.disabled = true;
        submitBtn.setAttribute('data-busy', '');
        submitBtn.innerHTML = '<svg class="icon" aria-hidden="true"><use href="#i-spinner"></use></svg> Procesando...';
    }

    fetch(getApiSaveCartUrl(), {
        method: 'POST',
        headers: {
            'Content-Type': 'application/json',
            'X-CSRF-TOKEN': document.querySelector('meta[name="_csrf"]')?.content
        },
        body: JSON.stringify(payload)
    })
    .then(response => response.json())
    .then(data => {
        if (data.status === 'success') {
            // An order that must be paid first goes to the payment page whatever was chosen
            if (data.payFirst || paymentMethod === 'online') {
                window.location.assign(getTenantPrefix() + '/select-payment');
            } else {
                window.location.assign(getOrderConfirmationUrl());
            }
        } else {
            showToast("Error al crear el pedido: " + (data.message || "Error desconocido"));
            if (submitBtn) {
                submitBtn.disabled = false;
                submitBtn.removeAttribute('data-busy');
                submitBtn.innerHTML = '<svg class="icon" aria-hidden="true"><use href="#i-send"></use></svg> Confirmar y enviar';
            }
        }
    })
    .catch(error => {
        console.error('Error submitting order:', error);
        showToast("Error de conexión al enviar el pedido.");
        if (submitBtn) {
            submitBtn.disabled = false;
            submitBtn.removeAttribute('data-busy');
            submitBtn.innerHTML = '<svg class="icon" aria-hidden="true"><use href="#i-send"></use></svg> Confirmar y enviar';
        }
    });
}

// Start new order
function startNewOrder() {
    document.getElementById('menuSection').hidden = false;
    updateStep(1);
    updateMobileCartBarVisibility();
}

// Update step indicator
function updateStep(step) {
    // Reset all steps
    for (let i = 1; i <= 4; i++) {
        const stepElement = document.getElementById(`step${i}`);
        if (!stepElement) continue;
        stepElement.classList.remove('active', 'completed');
        if (i < step) {
            stepElement.classList.add('completed');
        } else if (i === step) {
            stepElement.classList.add('active');
        }
    }
}

// Show toast notification
function showToast(message) {
    // Create toast element
    const toastContainer = document.getElementById('toastContainer') || createToastContainer();

    loadFragments(getToastUrl(), { message: message })
        .then(html => {
            const div = document.createElement('div');
            div.innerHTML = html;
            const toast = div.firstElementChild;
            toastContainer.appendChild(toast);

            // Auto remove after 3 seconds
            setTimeout(() => {
                if (toast.parentNode) {
                    toast.parentNode.removeChild(toast);
                }
            }, 3000);
        })
        .catch(error => console.error('Error:', error));
}

// Create toast container if it doesn't exist
function createToastContainer() {
    const container = document.createElement('div');
    container.id = 'toastContainer';
    container.className = 'toast-container';
    document.body.appendChild(container);
    return container;
}

function loadFragments(url, payload = cart) {
    return fetch(url, {
        method: 'POST',
        headers: {
            'Content-Type': 'application/json',
            'X-CSRF-TOKEN': document.querySelector('meta[name="_csrf"]')?.content
        },
        body: JSON.stringify(payload)
    })
        .then(response => response.text().then(text => {
            // A rejected cart (e.g. a product that just sold out) comes back as the reason in plain text
            if (!response.ok) throw new Error(text);
            return text;
        }));
}