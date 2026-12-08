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
use crate::attr::Attr;
use crate::error::{Error, Result};
use js_sys::Promise;
use serde_json::{Number, Value};
use std::fmt;
use std::str::FromStr;
use wasm_bindgen::{JsCast, UnwrapThrowExt};
use web_sys::{
    Document, Element, HtmlElement, HtmlInputElement, HtmlSelectElement,
    HtmlTextAreaElement, MouseEvent, Storage, Window,
};

/// Check for items containing a search string (lower case)
pub trait ContainsLower {
    fn contains_lower(self, search: &str) -> bool;
}

impl ContainsLower for &str {
    fn contains_lower(self, search: &str) -> bool {
        self.to_lowercase().contains(search)
    }
}

impl ContainsLower for Option<&str> {
    fn contains_lower(self, search: &str) -> bool {
        self.unwrap_or("").to_lowercase().contains(search)
    }
}

impl ContainsLower for &Option<String> {
    fn contains_lower(self, search: &str) -> bool {
        self.as_deref()
            .unwrap_or("")
            .to_lowercase()
            .contains(search)
    }
}

/// Get `str` reference from an `Option`
pub fn opt_ref(val: &Option<impl AsRef<str>>) -> &str {
    match val {
        Some(v) => v.as_ref(),
        None => "",
    }
}

/// Get `String` from an `Option`
pub fn opt_str(val: Option<impl ToString>) -> String {
    match val {
        Some(v) => v.to_string(),
        None => String::new(),
    }
}

/// An optional value which has impl Display
#[derive(Debug)]
pub struct OptVal<T>(pub Option<T>);

impl<T> fmt::Display for OptVal<T>
where
    T: fmt::Display,
{
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        match &self.0 {
            Some(v) => write!(f, "{v}"),
            None => Ok(()),
        }
    }
}

impl From<OptVal<bool>> for Value {
    fn from(val: OptVal<bool>) -> Self {
        match val.0 {
            Some(b) => Value::Bool(b),
            None => Value::Null,
        }
    }
}

impl From<OptVal<u16>> for Value {
    fn from(val: OptVal<u16>) -> Self {
        match val.0 {
            Some(num) => Value::Number(num.into()),
            None => Value::Null,
        }
    }
}

impl From<OptVal<u32>> for Value {
    fn from(val: OptVal<u32>) -> Self {
        match val.0 {
            Some(num) => Value::Number(num.into()),
            None => Value::Null,
        }
    }
}

impl From<OptVal<i32>> for Value {
    fn from(val: OptVal<i32>) -> Self {
        match val.0 {
            Some(num) => Value::Number(num.into()),
            None => Value::Null,
        }
    }
}

impl From<OptVal<f32>> for Value {
    fn from(val: OptVal<f32>) -> Self {
        match val.0 {
            Some(num) => match Number::from_f64(num.into()) {
                Some(num) => Value::Number(num),
                None => Value::Null,
            },
            None => Value::Null,
        }
    }
}

impl From<OptVal<f64>> for Value {
    fn from(val: OptVal<f64>) -> Self {
        match val.0 {
            Some(num) => match Number::from_f64(num) {
                Some(num) => Value::Number(num),
                None => Value::Null,
            },
            None => Value::Null,
        }
    }
}

impl From<OptVal<String>> for Value {
    fn from(val: OptVal<String>) -> Self {
        match val.0 {
            Some(s) => Value::String(s),
            None => Value::Null,
        }
    }
}

/// Get the DOM window
pub fn window() -> Result<Window> {
    web_sys::window()
        .ok_or(Error::NoWindow())
        .inspect_err(|e| log::error!("window: {e:?}"))
}

/// Async sleep for ms milliseconds
pub async fn sleep(ms: i32) {
    if let Err(e) = Promise::new(&mut |res, _r| {
        if let Ok(window) = window()
            && let Err(e) = window
                .set_timeout_with_callback_and_timeout_and_arguments_0(&res, ms)
        {
            log::error!("Couldn't set timeout: {e:?}");
        }
    })
    .await
    {
        log::error!("Couldn't await sleep promise: {e:?}");
    }
}

/// Wrapper for web_sys Document
pub struct Doc(pub Document);

impl Doc {
    /// Get the document as result
    pub fn new() -> Result<Self> {
        let doc = window()?
            .document()
            .ok_or(Error::NoDocument())
            .inspect_err(|e| log::error!("document: {e:?}"))?;
        Ok(Doc(doc))
    }

    /// Get document
    pub fn get() -> Self {
        Doc::new().unwrap_throw()
    }

    /// Get body
    pub fn body(&self) -> Result<HtmlElement> {
        self.0
            .body()
            .ok_or(Error::MissingElement())
            .inspect_err(|e| log::error!("body: {e:?}"))
    }

    /// Get the document element
    pub fn doc_elem(&self) -> Option<Element> {
        let el = self.0.document_element();
        if el.is_none() {
            log::error!("doc_elem: None");
        }
        el
    }

    /// Get an element by ID and attempt to cast it
    pub fn opt_elem<E: JsCast>(&self, id: &str) -> Option<E> {
        self.0
            .get_element_by_id(id)?
            .dyn_into::<E>()
            .inspect_err(|e| log::error!("opt_elem: {id} {e:?}"))
            .ok()
    }

    /// Get an element by ID and cast it
    pub fn elem<E: JsCast>(&self, id: &str) -> Result<E> {
        self.opt_elem(id).ok_or(Error::CastFail(id.to_string()))
    }

    /// Get a single element with query_selector and cast it
    pub fn query<E: JsCast>(&self, query: &str) -> Option<E> {
        self.0
            .query_selector(query)
            .inspect_err(|e| log::error!("query: {query} {e:?}"))
            .ok()??
            .dyn_into::<E>()
            .inspect_err(|e| log::error!("query: {query} {e:?}"))
            .ok()
    }

    /// Get and parse a `select` element value
    pub fn select_parse<T: FromStr>(&self, id: &str) -> Option<T> {
        self.opt_elem::<HtmlSelectElement>(id)
            .and_then(|el| el.value().parse().ok())
    }

    /// Get and parse an `input` element value
    pub fn input_parse<T: FromStr>(&self, id: &str) -> Option<T> {
        self.opt_elem::<HtmlInputElement>(id)
            .and_then(|el| el.value().trim().parse().ok())
    }

    /// Get and parse an optional `input` element string
    pub fn input_option_string(&self, id: &str) -> Option<String> {
        self.input_parse::<String>(id).filter(|v| !v.is_empty())
    }

    /// Get a boolean `input` element value
    pub fn input_bool(&self, id: &str) -> bool {
        self.opt_elem::<HtmlInputElement>(id)
            .map(|el| el.checked())
            .unwrap_or_default()
    }

    /// Get and parse a `textarea` element value
    pub fn text_area_parse<T: FromStr>(&self, id: &str) -> Option<T> {
        self.opt_elem::<HtmlTextAreaElement>(id)
            .and_then(|el| el.value().trim().parse().ok())
    }

    /// Check if the document is full screen
    pub fn is_fullscreen(&self) -> bool {
        self.0.fullscreen_element().is_some()
    }

    /// Request full screen mode
    pub fn request_fullscreen(&self, yes: bool) {
        if yes {
            self.doc_elem().inspect(|el| {
                if let Err(e) = el.request_fullscreen() {
                    log::error!("request_fullscreen: {e:?}");
                }
            });
        } else {
            self.0.exit_fullscreen();
        }
    }
}

/// Mapping of fields on a Setup view
pub struct Fields {
    doc: Doc,
    obj: Attr,
}

/// Check if an `input` element field has changed
pub trait Input<T> {
    /// Check an `input` element
    fn changed_input(&mut self, id: &str, val: T);
}

/// Check if a `textarea` element field has changed
pub trait TextArea<T> {
    /// Check a `textarea` element
    fn changed_text_area(&mut self, id: &str, val: T);
}

/// Check if a `select` element field has changed
pub trait Select<T> {
    /// Check a `select` element
    fn changed_select(&mut self, id: &str, val: T);
}

impl From<Fields> for String {
    fn from(fields: Fields) -> String {
        fields.obj.into()
    }
}

impl From<Fields> for Attr {
    fn from(fields: Fields) -> Attr {
        fields.obj
    }
}

impl Fields {
    /// Create a new fields mapping
    pub fn new() -> Self {
        let doc = Doc::get();
        let obj = Attr::new();
        Fields { doc, obj }
    }
}

impl Input<&String> for Fields {
    fn changed_input(&mut self, id: &str, val: &String) {
        if let Some(parsed) = self.doc.input_parse::<String>(id)
            && &parsed != val
        {
            self.obj.str(id, &parsed);
        }
    }
}

impl Input<&Option<String>> for Fields {
    fn changed_input(&mut self, id: &str, val: &Option<String>) {
        let parsed = self.doc.input_option_string(id);
        if parsed.as_deref() != val.as_deref() {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Input<u16> for Fields {
    fn changed_input(&mut self, id: &str, val: u16) {
        if let Some(parsed) = self.doc.input_parse::<u16>(id)
            && parsed != val
        {
            self.obj.insert(id, Value::Number(parsed.into()));
        }
    }
}

impl Input<u32> for Fields {
    fn changed_input(&mut self, id: &str, val: u32) {
        if let Some(parsed) = self.doc.input_parse::<u32>(id)
            && parsed != val
        {
            self.obj.insert(id, Value::Number(parsed.into()));
        }
    }
}

impl Input<f32> for Fields {
    fn changed_input(&mut self, id: &str, val: f32) {
        if let Some(parsed) = self.doc.input_parse::<f32>(id)
            && parsed != val
            && let Some(val) = Number::from_f64(parsed.into())
        {
            self.obj.insert(id, Value::Number(val));
        }
    }
}

impl Input<f64> for Fields {
    fn changed_input(&mut self, id: &str, val: f64) {
        if let Some(parsed) = self.doc.input_parse::<f64>(id)
            && parsed != val
            && let Some(val) = Number::from_f64(parsed)
        {
            self.obj.insert(id, Value::Number(val));
        }
    }
}

impl Input<bool> for Fields {
    fn changed_input(&mut self, id: &str, val: bool) {
        let parsed = self.doc.input_bool(id);
        if parsed != val {
            self.obj.bool(id, parsed);
        }
    }
}

impl Input<Option<bool>> for Fields {
    fn changed_input(&mut self, id: &str, val: Option<bool>) {
        let parsed = Some(self.doc.input_bool(id));
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Input<Option<u16>> for Fields {
    fn changed_input(&mut self, id: &str, val: Option<u16>) {
        let parsed = self.doc.input_parse::<u16>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Input<Option<u32>> for Fields {
    fn changed_input(&mut self, id: &str, val: Option<u32>) {
        let parsed = self.doc.input_parse::<u32>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Input<Option<f32>> for Fields {
    fn changed_input(&mut self, id: &str, val: Option<f32>) {
        let parsed = self.doc.input_parse::<f32>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Input<Option<f64>> for Fields {
    fn changed_input(&mut self, id: &str, val: Option<f64>) {
        let parsed = self.doc.input_parse::<f64>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl TextArea<&String> for Fields {
    fn changed_text_area(&mut self, id: &str, val: &String) {
        if let Some(parsed) = self.doc.text_area_parse::<String>(id)
            && &parsed != val
        {
            self.obj.str(id, &parsed);
        }
    }
}

impl TextArea<&Option<String>> for Fields {
    fn changed_text_area(&mut self, id: &str, val: &Option<String>) {
        let parsed = self.doc.text_area_parse::<String>(id);
        if &parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Select<&String> for Fields {
    fn changed_select(&mut self, id: &str, val: &String) {
        if let Some(parsed) = self.doc.select_parse::<String>(id)
            && &parsed != val
        {
            self.obj.str(id, &parsed);
        }
    }
}

impl Select<&Option<String>> for Fields {
    fn changed_select(&mut self, id: &str, val: &Option<String>) {
        let parsed = self.doc.select_parse::<String>(id);
        if &parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Select<u8> for Fields {
    fn changed_select(&mut self, id: &str, val: u8) {
        if let Some(parsed) = self.doc.select_parse::<u8>(id)
            && parsed != val
        {
            self.obj.insert(id, Value::Number(parsed.into()));
        }
    }
}

impl Select<u16> for Fields {
    fn changed_select(&mut self, id: &str, val: u16) {
        if let Some(parsed) = self.doc.select_parse::<u16>(id)
            && parsed != val
        {
            self.obj.insert(id, Value::Number(parsed.into()));
        }
    }
}

impl Select<u32> for Fields {
    fn changed_select(&mut self, id: &str, val: u32) {
        if let Some(parsed) = self.doc.select_parse::<u32>(id)
            && parsed != val
        {
            self.obj.insert(id, Value::Number(parsed.into()));
        }
    }
}

impl Select<Option<u32>> for Fields {
    fn changed_select(&mut self, id: &str, val: Option<u32>) {
        let parsed = self.doc.select_parse::<u32>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

impl Select<Option<i32>> for Fields {
    fn changed_select(&mut self, id: &str, val: Option<i32>) {
        let parsed = self.doc.select_parse::<i32>(id);
        if parsed != val {
            self.obj.insert(id, OptVal(parsed).into());
        }
    }
}

/// Show an element
pub fn show_elem(id: &str) -> Result<()> {
    if let Some(el) = Doc::get().opt_elem::<HtmlElement>(id) {
        el.class_list().remove_1("hidden")?;
        el.class_list().add_1("show")?;
    }
    Ok(())
}

/// Hide an element
pub fn hide_elem(id: &str) -> Result<()> {
    if let Some(el) = Doc::get().opt_elem::<HtmlElement>(id) {
        el.class_list().remove_1("show")?;
        el.class_list().add_1("hidden")?;
    }
    Ok(())
}

/// Get mouse event coordinates relative to element, not event target
pub fn relative_coords(target: &Element, me: &MouseEvent) -> (i32, i32) {
    let bounds = target.get_bounding_client_rect();
    (
        me.client_x() - bounds.left() as i32,
        me.client_y() - bounds.top() as i32,
    )
}

/// Enum to interface with web storage API (localStorage)
#[derive(Debug)]
pub enum LocalStorage {
    /// Last selected view tab on expanded card
    CardView,
    /// Last expanded card layout, or style attribute if moved/resized
    CardLayout,
    /// Last location of sidebar (left/right)
    SidebarLoc,
}

impl LocalStorage {
    /// Get the localStorage
    fn local_storage() -> Result<Storage> {
        window()?.local_storage()?.ok_or(Error::NoStorage())
    }

    /// Get value for key in localStorage
    pub fn get(self) -> Result<Option<String>> {
        Ok(Self::local_storage()?.get_item(&self.to_string())?)
    }

    /// Set a key/value pair in localStorage
    pub fn set<T: Into<String>>(self, v: T) {
        Self::local_storage().map_or_else(
            |e| log::warn!("Couldn't fetch localStorage: {e:?}"),
            |s| {
                let r = s.set_item(&self.to_string(), &v.into());
                if let Err(e) = r {
                    log::warn!("Couldn't set item in localStorage: {e:?}");
                }
            },
        );
    }

    /// Unmap a key in localStorage
    pub fn unmap(self) {
        Self::local_storage().map_or_else(
            |e| log::warn!("Couldn't fetch localStorage: {e:?}"),
            |s| {
                let r = s.remove_item(&self.to_string());
                if let Err(e) = r {
                    log::warn!("Couldn't remove item from localStorage: {e:?}");
                }
            },
        );
    }
}

impl fmt::Display for LocalStorage {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Debug::fmt(self, f)
    }
}
