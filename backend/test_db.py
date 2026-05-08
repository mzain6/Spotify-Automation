import asyncio
from database import init_db, create_session, list_sessions

async def test():
    print("Initializing DB...")
    await init_db()
    
    print("Testing list_sessions...")
    try:
        sessions = await list_sessions()
        print(f"Current sessions count: {len(sessions)}")
    except Exception as e:
        print(f"list_sessions FAILED: {e}")
        return

    print("Testing create_session...")
    try:
        new_sess = await create_session(
            task_id=1,
            device_id="test_device",
            start_time="2026-05-08T16:00:00Z",
            end_time="2026-05-08T17:00:00Z",
            song_limit=5
        )
        print(f"create_session SUCCESS: {new_sess}")
    except Exception as e:
        print(f"create_session FAILED: {e}")

if __name__ == "__main__":
    asyncio.run(test())
