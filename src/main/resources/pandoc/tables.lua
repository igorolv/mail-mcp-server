-- Unwrap complex or presentation tables into normal Markdown blocks while
-- keeping flat multi-column data tables as GFM pipe tables (with attributes
-- stripped so -t gfm-raw_html never emits raw HTML or [TABLE] placeholders).

local function has_line_break(inlines)
  for _, item in ipairs(inlines) do
    if item.t == "LineBreak" then return true end
    if item.content and has_line_break(item.content) then return true end
  end
  return false
end

local function is_simple_cell(cell)
  if cell.row_span ~= 1 or cell.col_span ~= 1 then return false end
  if #cell.contents > 1 then return false end
  if #cell.contents == 1 then
    local blk = cell.contents[1]
    if blk.t ~= "Plain" and blk.t ~= "Para" then return false end
    if has_line_break(blk.content) then return false end
  end
  return true
end

local function is_data_table(el)
  if el.attr.attributes["role"] == "presentation" then return false end
  if #el.colspecs < 2 then return false end
  if el.head and #el.head.rows > 1 then return false end
  if el.foot and #el.foot.rows > 0 then return false end
  if #el.bodies > 1 then return false end
  local function check_rows(rows)
    for _, row in ipairs(rows) do
      for _, cell in ipairs(row.cells) do
        if not is_simple_cell(cell) then return false end
      end
    end
    return true
  end
  if el.head and not check_rows(el.head.rows) then return false end
  for _, body in ipairs(el.bodies) do
    if #body.head > 0 or body.row_head_columns > 0 or not check_rows(body.body) then return false end
  end
  return true
end

function Table(el)
  if is_data_table(el) then
    el.attr = pandoc.Attr()
    el.caption = pandoc.Caption()
    if el.head then el.head.attr = pandoc.Attr() end
    if el.foot then el.foot.attr = pandoc.Attr() end
    for i, spec in ipairs(el.colspecs) do
      el.colspecs[i] = {spec[1], nil}
    end
    for _, body in ipairs(el.bodies) do
      body.attr = pandoc.Attr()
      for _, row in ipairs(body.body) do
        row.attr = pandoc.Attr()
        for _, cell in ipairs(row.cells) do cell.attr = pandoc.Attr() end
      end
    end
    if el.head then
      for _, row in ipairs(el.head.rows) do
        row.attr = pandoc.Attr()
        for _, cell in ipairs(row.cells) do cell.attr = pandoc.Attr() end
      end
    end
    return el
  end
  local blocks = pandoc.List()
  local function add_rows(rows)
    for _, row in ipairs(rows) do
      for _, cell in ipairs(row.cells) do
        blocks:extend(cell.contents)
      end
    end
  end
  if el.head then add_rows(el.head.rows) end
  for _, body in ipairs(el.bodies) do
    add_rows(body.head)
    add_rows(body.body)
  end
  if el.foot then add_rows(el.foot.rows) end
  return blocks
end
