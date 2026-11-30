# Pick route on the warehouse map: the frontend contract

A pick task now tells the picker where its cartons are and how to walk there, the same way a putaway trip does
(issue #410). Draw it with the putaway trip's map screen: the stop and point shapes are the same.

## The call

```
GET /api/v1/fulfillment/tasks/{taskId}/route        permission fulfillment pick lists READ (same as /pick-lines)
-> 200 data: [ {sequence, locationCode, x, y, path: [{x, y}, ...], lineIds: [uuid, ...]}, ... ]
```

- **Stops are the bins of the OPEN lines**, one stop per bin however many cartons are there; `lineIds` names the
  pick lines (from `GET …/pick-lines`) to show at that stop.
- **Order:** nearest first, measured from the bin of the last carton taken; before any carton is taken, from the
  task's staging area (STAGING task), else from the warehouse's dispatch area (the first by code when it has
  several), else, with neither on the map, from the first bin by code. Call it again after every scan
  (`POST …/pick-lines/{lineId}/confirmation`): the order starts again from where the picker now stands.
- **`x`, `y`:** where the picker stands, in metres on the warehouse map (the same unit as the map endpoints).
- **`path`:** the line to walk to the stop, round shelves, walls and closed doors: from where the picker is for the
  first stop, then from the stop before. `null` when it cannot be drawn: draw a straight segment instead.
- **A bin the map cannot place** comes last with `x`, `y` and `path` all `null`: list it, do not draw it.
- **Empty list** once nothing is left to pick. Not an error.
- **Advice only:** the picker may scan the lines in any order; nothing is refused for leaving the route.

## Which cartons a task gets

Unchanged for the screen, worth knowing: allocation is still FIFO by **receipt day**, and among cartons received the
same day the one nearest the walk is taken - the walk starting at the warehouse's dispatch area - so a task's cartons tend to lie close together (decided 2026-11-29).
