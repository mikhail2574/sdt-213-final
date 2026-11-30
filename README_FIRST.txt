CORE PLATFORM & ADMIN SUBMISSION PACKAGE

Team members:
- Mykhailo Naumenko
- Yaroslav Kalinichenko
- Vladyslav Konrad

SUBMISSION DOCUMENT
Core_Platform_Admin_Project_Submission.docx
The single Word document for Phase II: Project Overview, User's Guide,
Project Schedule, Use Case Diagram and Scenarios, Object Identification
and CRC Cards, Class Diagram and Class Descriptions, Test Plan and
Initial Prototype.

DIAGRAMS (draw.io)
use-case-diagram.drawio.png
class-diagram.drawio.png
Both are draw.io files saved as PNG. Open them at app.diagrams.net to edit.

SUPPORTING TEAM DOCUMENTS
- Team_Journal.docx (one journal for the team)
- Time_Log_Mykhailo.docx, Time_Log_Yaroslav.docx, Time_Log_Vladyslav.docx (individual time logs)
- Evaluation.pdf (peer evaluation)
- recordings.txt (link to the weekly meeting recordings)

RUNNABLE PROJECT
Core_Platform_Admin_App/
Windows quick start from this folder: .\dev.cmd
Stop local servers and containers: .\dev.cmd stop
Open its README.md for launch instructions and demo credentials.

INTEGRATED MODULES
Academic_Scheduling_Module/  (Git submodule: Team 3's Academic Scheduling,
                              branch feature/core-platform-updates)
Clone with: git clone --recurse-submodules <repo-url>
Existing clone: git submodule update --init
Start Core + Academic Scheduling + local fake Canvas: .\dev.cmd -Integrations
Canvas LMS: see "Integrations" in Core_Platform_Admin_App/README.md.
