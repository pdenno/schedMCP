**TMAC Electrical Assemblies**

One relevant SMM scenario is a custom manufacturer of generator controls, switchgear, and power-control building packages.
The company builds engineered-to-order electrical assemblies with multiple routings, including engineering/design review, panel fabrication, wiring, testing, quality inspection, and final shipment.

Demand is increasing rapidly, and leadership wants to grow from roughly 50 units per month toward 200 units per month, but the current scheduling system struggles to synchronize engineering releases, material availability, skilled labor, and test capacity.

The core manufacturing challenges include long and variable lead times, incomplete job readiness at release, bottlenecks in wiring and final test, material shortages that interrupt flow, and
difficulty prioritizing work when customer expedites conflict with planned production.

A scheduling assistant could help by reviewing open jobs, identifying resource conflicts, flagging jobs not ready to start, highlighting bottleneck load, and recommending sequencing decisions based on due dates, material status, routing constraints, and available capacity.

Below I also included a small sample job list for testing the scheduling-assistant concept.

**Sample job data:**

| **Job\_ID** | **Customer** | **Product** | **Qty** | **Due\_Date** | **Current Status** | **Next Operation** | **Estimated Hours** | **Primary Constraint** | **Bottleneck Flag** |
| - | - | - | - | - | - | - | - | - | - |
| J1001 | Utility Contractor | Generator Control Panel | 4 | 5/8/2026 | Released | Wiring | 48 | Skilled wiring technicians | Yes |
| J1002 | Data Center OEM | Switchgear Assembly | 2 | 5/12/2026 | Waiting on material | Panel Fabrication | 32 | Copper busbar availability | No |
| J1003 | Industrial Customer | Power Control Building | 1 | 5/20/2026 | Engineering complete | Electrical Assembly | 80 | Final test capacity | Yes |
| J1004 | Municipal Customer | Transfer Switch Package | 6 | 5/15/2026 | In process | Final Test | 36 | Test bay availability | Yes |
| J1005 | Oil & Gas Customer | Control Cabinet Retrofit | 3 | 5/10/2026 | Released | Mechanical Assembly | 24 | Shared assembly labor | No |


In this example, the likely **chokepoints are** **wiring labor and final test capacity**.

SchedulerTBD could be used to show that releasing more jobs into fabrication will not improve delivery unless wiring and test constraints are protected, sequenced, and managed as the pacing resources.
