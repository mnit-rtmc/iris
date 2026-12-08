// Copyright (C) 2022-2026  Minnesota Department of Transportation
//
// This program is free software; you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation; either version 2 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.
//
use crate::app::{self, DeferredAction};
use crate::domevent::{EventTp, MouseTp};
use crate::eid;
use crate::error::Result;
use crate::fetch::Uri;
use crate::helper::spawn_future;
use crate::joystick;
use crate::query::QueryParam;
use crate::sidebar;
use crate::sse;
use crate::util::{self, Doc, LocalStorage};
use wasm_bindgen::closure::Closure;
use wasm_bindgen::prelude::wasm_bindgen;
use wasm_bindgen::{JsCast, JsError};
use web_sys::{
    Element, Event, GamepadEvent, HtmlElement, HtmlInputElement, KeyboardEvent,
    MouseEvent, NavigateEvent, ResizeObserver, ResizeObserverEntry,
    ToggleEvent,
};

/// Application starting function
#[wasm_bindgen(start)]
pub async fn start() -> core::result::Result<(), JsError> {
    crate::panic::set_hook_once();
    wasm_log::init(wasm_log::Config::new(log::Level::Info));
    log::info!("Started");
    Ok(add_listeners()?)
}

/// Add event listeners
fn add_listeners() -> Result<()> {
    add_interval_callback()?;
    add_navigate_callback()?;
    crate::map::add_listeners()?;
    sidebar::add_listeners()?;
    let doc = Doc::new()?;
    add_contextmenu_listener(&doc)?;
    crate::menu::add_listeners(&doc)?;
    add_mouse_listener(&doc)?;
    let body = doc.body()?;
    add_gamepad_listener()?;
    add_input_enter_listener(&doc.elem("login_pass")?)?;
    add_toggle_listener(&body)?;
    add_resize_observer(&body)?;
    spawn_future(finish_init());
    Ok(())
}

/// Finish initialization
async fn finish_init() -> Result<()> {
    let _ = sidebar::set_loc_from_storage().await;
    sse::add_listener();
    match Uri::from("/iris/api/login").get().await {
        Ok(user) => {
            let Some(user) = user.as_string() else {
                log::warn!("finish_init: bad JS string");
                return Ok(());
            };
            sidebar::login(user).await?;
            trigger_reload()?;
            Ok(())
        }
        Err(err) => {
            if let Err(e) = trigger_reload() {
                log::warn!("finish_init: {e:?}");
            }
            Err(err)
        }
    }
}

/// Trigger reload (on Navigation API)
fn trigger_reload() -> Result<()> {
    let window = util::window()?;
    let navigation = window.navigation();
    // NOTE: reload will trigger a NavigateEvent for handle_navigate
    navigation.reload();
    Ok(())
}

/// Add callback for regular interval checks
fn add_interval_callback() -> Result<()> {
    let window = util::window()?;
    let closure: Closure<dyn Fn()> = Closure::new(handle_tick_interval);
    window.set_interval_with_callback_and_timeout_and_arguments_0(
        closure.as_ref().unchecked_ref(),
        app::TICK_INTERVAL,
    )?;
    closure.forget();
    Ok(())
}

/// Handle a tick interval
fn handle_tick_interval() {
    app::tick_tock();
    while let Some(action) = app::next_action() {
        match action {
            DeferredAction::FetchStationData => {
                crate::map::fetch_station_data()
            }
            DeferredAction::HideToast => {
                if let Err(e) = util::hide_elem(eid::TOAST) {
                    log::warn!("hide_toast: {e:?}");
                }
            }
            DeferredAction::RefreshList => sidebar::handle_res_change(),
            DeferredAction::MakeEventSource => sse::add_listener(),
            DeferredAction::SetNotifyState(ns) => sse::set_notify_state(ns),
        }
    }
}

/// Add callback for navigate events
fn add_navigate_callback() -> Result<()> {
    let window = util::window()?;
    let navigation = window.navigation();
    let closure: Closure<dyn Fn(_)> = Closure::new(handle_navigate);
    navigation.add_event_listener_with_callback(
        "navigate",
        closure.as_ref().unchecked_ref(),
    )?;
    closure.forget();
    Ok(())
}

/// Handle a navigate event (new URL)
fn handle_navigate(ev: NavigateEvent) {
    log::trace!("handle_navigate: {ev:?}");
    if ev.can_intercept() && !ev.hash_change() {
        let url = ev.destination().url();
        log::debug!("navigate to: {url}");
        let _ = ev.intercept();
        if let Ok(query) = url.parse::<QueryParam>() {
            spawn_future(sidebar::update_query(query));
        }
    }
}

/// Add a contextmenu event listener to an element
fn add_contextmenu_listener(doc: &Doc) -> Result<()> {
    let closure: Closure<dyn Fn(_)> = Closure::new(|e: Event| {
        e.prevent_default();
    });
    doc.0.add_event_listener_with_callback(
        "contextmenu",
        closure.as_ref().unchecked_ref(),
    )?;
    closure.forget();
    Ok(())
}

/// Add a mouse event listener to an element
fn add_mouse_listener(doc: &Doc) -> Result<()> {
    let closure: Closure<dyn Fn(_)> = Closure::new(|e: Event| {
        if let Ok(me) = e.dyn_into::<MouseEvent>()
            && let Some(Ok(target)) =
                me.target().map(|e| e.dyn_into::<Element>())
        {
            handle_mouse_ev(me, &target);
        }
    });
    doc.0.add_event_listener_with_callback(
        "mousedown",
        closure.as_ref().unchecked_ref(),
    )?;
    doc.0.add_event_listener_with_callback(
        "mousemove",
        closure.as_ref().unchecked_ref(),
    )?;
    doc.0.add_event_listener_with_callback(
        "mouseup",
        closure.as_ref().unchecked_ref(),
    )?;
    closure.forget();
    Ok(())
}

/// Handle a mouse event
fn handle_mouse_ev(me: MouseEvent, target: &Element) {
    let Ok(tp) = MouseTp::try_from(&me) else {
        log::error!("handle_mouse_ev, unknown event: {me:?}");
        return;
    };

    // If card is dismissed (non-card clicked), clear view
    if tp == MouseTp::Down
        && !target.closest(".card-expanded").is_ok_and(|c| c.is_some())
        && !target.closest(".card-compact").is_ok_and(|c| c.is_some())
    {
        let _ = LocalStorage::CardView.unmap();
    }

    // Ignore if not primary button, or not a mouseup
    if !(me.buttons() & 1 == 1 || tp == MouseTp::Up) {
        return;
    }

    // check for "grab" events
    if handle_grab(&me, tp, target) {
        return;
    }

    // check for card events
    handle_mouse_card(target.id(), tp);

    // check for "joystick" events
    match tp {
        MouseTp::Up | MouseTp::Move => {
            let sticks = Doc::get().0.get_elements_by_class_name("joystick");
            for i in 0..sticks.length() {
                if let Some(stick) = sticks.item(i) {
                    // x and y ignored by mouseup, but not mousemove
                    spawn_future(joystick::handle_mouse_event(
                        stick.id(),
                        tp,
                        me.x(),
                        me.y(),
                    ));
                }
            }
        }
        MouseTp::Down => {
            if Some("joystick") == target.get_attribute("class").as_deref() {
                spawn_future(joystick::handle_mouse_event(
                    target.id(),
                    tp,
                    me.x(),
                    me.y(),
                ));
            }
        }
    }
}

/// Handle a "grab" event on an element, return `true` if a grab is handled
fn handle_grab(me: &MouseEvent, tp: MouseTp, target: &Element) -> bool {
    if tp == MouseTp::Down
        && target
            .get_attribute("class")
            .is_some_and(|o| o.contains("grab-handle"))
        && let Some(Ok(parent)) =
            target.parent_element().map(|e| e.dyn_into::<HtmlElement>())
        && let Some(Ok(card)) =
            parent.parent_element().map(|e| e.dyn_into::<HtmlElement>())
    {
        do_handle_grab(me, tp, card);
        true
    } else if let Some(el) = Doc::get().query::<HtmlElement>("li[data-grabbed]")
    {
        if tp == MouseTp::Down {
            // Down on different element, so release current
            do_handle_grab(me, MouseTp::Up, el);
        } else {
            do_handle_grab(me, tp, el);
        }
        true
    } else {
        false
    }
}

/// Handle a "grab" event to reposition an element
fn do_handle_grab(me: &MouseEvent, tp: MouseTp, target: HtmlElement) {
    me.prevent_default();
    match tp {
        MouseTp::Down => {
            let (x, y) = util::relative_coords(&target, me);
            let _ =
                target.set_attribute("data-grabbed", &format!("{},{}", x, y));
        }
        MouseTp::Move => {
            // Move the element
            if let Some(d) = target.get_attribute("data-grabbed")
                && let Some((x, y)) = d.split_once(",")
                && let Ok(x) = x.parse::<i32>()
                && let Ok(y) = y.parse::<i32>()
                && let Some(doc) = Doc::get().doc_elem()
                && (0..doc.client_width()).contains(&me.client_x())
                && (0..doc.client_height()).contains(&me.client_y())
            {
                sidebar::clear_card_layout(&target);
                let _ = target
                    .style()
                    .set_property("top", &format!("{}px", me.client_y() - y));
                let _ = target
                    .style()
                    .set_property("left", &format!("{}px", me.client_x() - x));
            }
        }
        MouseTp::Up => {
            let _ = target.remove_attribute("data-grabbed");
            if let Some(l) = target.get_attribute("style") {
                let _ = LocalStorage::CardLayout.set(l);
            }
        }
    };
}

/// Handle a mouse event on an expanded card
fn handle_mouse_card(id: String, tp: MouseTp) {
    let tp = EventTp::Mouse(tp);
    if let Some(cv) = app::expanded_view()
        && cv.is_event_handled(id.as_str(), tp)
    {
        spawn_future(async move { cv.handle_event(&id, tp).await });
    }
}

/// Add the event listener for joystick/gamepad connections
fn add_gamepad_listener() -> Result<()> {
    // Starts polling a gamepad when connected, stops when disconnected
    let closure: Closure<dyn Fn(_)> = Closure::new(|e: Event| {
        if let Ok(gamepad_event) = e.dyn_into::<GamepadEvent>()
            && let Some(gamepad) = gamepad_event.gamepad()
        {
            if gamepad_event.type_() == "gamepadconnected" {
                let _ = joystick::update_gamepad_status(true);
                if let Err(e) = joystick::start_gamepad_poll(gamepad) {
                    log::error!("Couldn't start polling due to {e:?}");
                }
            } else {
                let _ = joystick::update_gamepad_status(false);
                if let Err(e) = joystick::stop_gamepad_poll(gamepad) {
                    log::error!("Couldn't stop polling due to {e:?}");
                }
            }
        }
    });
    let window = util::window()?;
    window.add_event_listener_with_callback(
        "gamepaddisconnected",
        closure.as_ref().unchecked_ref(),
    )?;
    window.add_event_listener_with_callback(
        "gamepadconnected",
        closure.as_ref().unchecked_ref(),
    )?;
    closure.forget();
    Ok(())
}

/// Add a `resize` observer for a CSS resize
pub fn add_resize_observer(el: &Element) -> Result<()> {
    let closure: Closure<dyn Fn(_)> =
        Closure::new(move |m: Vec<ResizeObserverEntry>| {
            for m in &m {
                if m.target().get_attribute("class").as_deref()
                    == Some("card-expanded")
                    && let Some(l) = m.target().get_attribute("style")
                {
                    let _ = LocalStorage::CardLayout.set(l);
                }
            }
        });

    let obs = ResizeObserver::new(closure.as_ref().unchecked_ref())?;
    obs.observe(el);
    closure.forget();

    app::set_card_resize_observer(obs);

    Ok(())
}

/// Add a `toggle` event listener to an element
fn add_toggle_listener(el: &Element) -> Result<()> {
    let closure: Closure<dyn Fn(_)> = Closure::new(|e: Event| {
        if let Ok(te) = e.dyn_into::<ToggleEvent>()
            && let Some(Ok(target)) =
                te.target().map(|el| el.dyn_into::<Element>())
            && te.new_state() == "closed"
        {
            // Remove style so compact card isn't a different size
            let _ = target.remove_attribute("style");
            let query = QueryParam::current_entry().with_sel("");
            spawn_future(sidebar::change_query(query));
        }
    });

    el.add_event_listener_with_callback_and_bool(
        "beforetoggle",
        closure.as_ref().unchecked_ref(),
        true,
    )?;
    closure.forget();

    Ok(())
}

/// Add enter/submit event listener to an element
fn add_input_enter_listener(el: &Element) -> Result<()> {
    let closure: Closure<dyn Fn(_)> = Closure::new(|e: Event| {
        if let (Some(Ok(target)), Ok(keydown_ev)) = (
            e.target().map(|e| e.dyn_into::<Element>()),
            e.dyn_into::<KeyboardEvent>(),
        ) && keydown_ev.key().as_str() == "Enter"
        {
            handle_input_enter(target.id());
        }
    });
    el.add_event_listener_with_callback(
        "keydown",
        closure.as_ref().unchecked_ref(),
    )?;
    closure.forget();
    Ok(())
}

/// Handle an input enter/submit event
fn handle_input_enter(id: String) {
    if id.as_str() == "login_pass" {
        spawn_future(handle_login());
    }
}

/// Handle login button press
pub async fn handle_login() -> Result<()> {
    let _ = LocalStorage::CardView.unmap();
    let doc = Doc::new()?;
    if let (Some(user), Some(pass)) = (
        doc.input_parse::<String>("login_user"),
        doc.input_parse::<String>("login_pass"),
    ) {
        let loading_bar = doc.opt_elem::<HtmlElement>("login_loading_bar");
        if let Some(l) = &loading_bar {
            l.set_class_name("loading_bar active")
        }
        let uri = Uri::from("/iris/api/login");
        let js = format!("{{\"username\":\"{user}\",\"password\":\"{pass}\"}}");
        let el = doc.elem::<HtmlInputElement>("login_pass")?;
        el.set_value("");
        util::hide_elem(eid::AUTH)?;
        uri.post(&js.into()).await?;
        // hide/deactivate loading bar
        if let Some(l) = &loading_bar {
            l.set_class_name("loading_bar")
        }
        finish_init().await
    } else {
        Ok(())
    }
}

/// Handle logout button press
pub async fn handle_logout() -> Result<()> {
    let uri = Uri::from("/iris/api/login");
    uri.delete().await?;
    sidebar::logout()?;
    trigger_reload()
}
